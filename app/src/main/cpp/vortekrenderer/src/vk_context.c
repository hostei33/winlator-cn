#include "vk_context.h"
#include "vulkan_helper.h"
#include "request_handler.h"
#include "sysvshared_memory.h"
#include "string_utils.h"
#include "jni_utils.h"

// Bridge for ICD-only host drivers (see vulkan_wrapper.h). initVulkanWrapper()
// fills this in when the loaded library exposes vk_icd* instead of the
// standard global entrypoints.
PFN_vkIcdGetInstanceProcAddr vortekIcdGetInstanceProcAddr = NULL;

PFN_vkVoidFunction VKAPI_CALL vortekIcdGetInstanceProcAddrShim(VkInstance instance, const char* pName) {
    return vortekIcdGetInstanceProcAddr ? vortekIcdGetInstanceProcAddr(instance, pName) : NULL;
}

// The request handler deserializes client supplied counts into stack arrays all
// over request_handler.c (submits, barriers, regions, descriptor writes, ...).
// bionic's default thread stack is 1 MiB, which heavy games blow through when
// they submit wide batches, so give this thread real headroom.
#define REQUEST_HANDLER_THREAD_STACK_SIZE (16 * 1024 * 1024)

// Every live context is listed here so destroyVkContext() can tell a real context
// from a pointer that was already released. The Java side clears a client's tag
// when it tears a context down, but a connection can still be shut down twice
// (handleExistingConnection() and killAllConnections() both funnel into
// handleConnectionShutdown()), and without this check the second call would walk
// freed memory: a garbage thread id fed to pthread_join(), then
// TextureDecoder_destroy() locking mutexes that were already destroyed.
static pthread_mutex_t trackedContextsMutex = PTHREAD_MUTEX_INITIALIZER;
static void** trackedContexts = NULL;
static int trackedContextCount = 0;
static int trackedContextsCapacity = 0;

static void trackContext(VkContext* context) {
    pthread_mutex_lock(&trackedContextsMutex);
    if (trackedContextCount == trackedContextsCapacity) {
        int newCapacity = trackedContextsCapacity > 0 ? trackedContextsCapacity * 2 : 8;
        void** grown = realloc(trackedContexts, newCapacity * sizeof(void*));
        if (grown) {
            trackedContexts = grown;
            trackedContextsCapacity = newCapacity;
        }
    }
    if (trackedContextCount < trackedContextsCapacity) trackedContexts[trackedContextCount++] = context;
    pthread_mutex_unlock(&trackedContextsMutex);
}

// Removes the context and reports whether it was still live.
static bool untrackContext(VkContext* context) {
    bool found = false;
    pthread_mutex_lock(&trackedContextsMutex);
    for (int i = 0; i < trackedContextCount; i++) {
        if (trackedContexts[i] != context) continue;
        trackedContexts[i] = trackedContexts[trackedContextCount - 1];
        trackedContextCount--;
        found = true;
        break;
    }
    pthread_mutex_unlock(&trackedContextsMutex);
    return found;
}

static void loadJMethods(JMethods* jmethods) {
    JNIEnv* env;
    (*jmethods->jvm)->AttachCurrentThread(jmethods->jvm, &env, NULL);
    jmethods->env = env;

    jclass cls = (*env)->GetObjectClass(env, jmethods->obj);
    jmethods->getWindowWidth = (*env)->GetMethodID(env, cls, "getWindowWidth", "(I)S");
    jmethods->getWindowHeight = (*env)->GetMethodID(env, cls, "getWindowHeight", "(I)S");
    jmethods->getWindowHardwareBuffer = (*env)->GetMethodID(env, cls, "getWindowHardwareBuffer", "(IZ)J");
    jmethods->updateWindowContent = (*env)->GetMethodID(env, cls, "updateWindowContent", "(I)V");
    jmethods->resizeWindow = (*env)->GetMethodID(env, cls, "resizeWindow", "(III)Z");
    jmethods->getPresentIntervalMs = (*env)->GetMethodID(env, cls, "getPresentIntervalMs", "()I");
}

static ExtraDataRequest* waitForExtraDataRequest(VkContext* context, uint16_t requestId) {
    ExtraDataRequest* result = NULL;
    uint32_t busyWaitIter = 0;

    while (context->status >= 0) {
        result = NULL;
        pthread_mutex_lock(&context->extraDataRequestsMutex);
        for (int i = 0; i < context->extraDataRequests.size; i++) {
            ExtraDataRequest* extraDataRequest = context->extraDataRequests.elements[i];
            if (extraDataRequest->requestId == requestId) {
                result = extraDataRequest;
                ArrayList_removeAt(&context->extraDataRequests, i);
                break;
            }
        }
        pthread_mutex_unlock(&context->extraDataRequestsMutex);

        if (result) break;
        busyWaitIter = busyWait(busyWaitIter);
    }

    return context->status >= 0 ? result : NULL;
}

static void* requestHandlerThread(void* param) {
    VkContext* context = param;
    loadJMethods(&context->jmethods);
    ExtraDataRequest* extraDataRequest = NULL;

    while (context->status >= 0) {
        int requestCode = vt_recv(context->serverRing, &context->inputBuffer, &context->inputBufferSize, &context->memoryPool);
        if (requestCode < 0) break;

        if (requestCode > INT16_MAX) {
            uint16_t requestId = requestCode & 0xffff;
            requestCode = requestCode >> 16;
            extraDataRequest = waitForExtraDataRequest(context, requestId);
            if (!extraDataRequest) break;
            context->inputBufferSize = extraDataRequest->size;
            context->inputBuffer = extraDataRequest->data;
        }
        else if (requestCode == REQUEST_CODE_GET_PIPELINE_READY) {
            uint64_t pendingPipelineId = *(uint64_t*)(context->inputBuffer + 0);
            VkPipeline pipeline = AsyncPipelineManager_getHandle(&context->asyncPipelineManager, pendingPipelineId);
            uint64_t pipelineId = pipeline ? (uint64_t)pipeline : 0;
            vt_send(context->clientRing, pipeline ? VK_SUCCESS : VK_NOT_READY, &pipelineId, sizeof(uint64_t));
        }
        else {
#if DEBUG_MODE
            println("handleRequest name=%s size=%d", requestCodeToString(requestCode), context->inputBufferSize);
#endif

            HandleRequestFunc handleRequestFunc = getHandleRequestFunc(requestCode);
            if (handleRequestFunc) handleRequestFunc(context);
        }

        mp_free(&context->memoryPool);

        if (extraDataRequest) {
            MEMFREE(extraDataRequest->data);
            MEMFREE(extraDataRequest);
        }

        context->inputBuffer = NULL;
        context->inputBufferSize = 0;
    }

    (*context->jmethods.jvm)->DetachCurrentThread(context->jmethods.jvm);
    mp_free(&context->memoryPool);
    return NULL;
}

static bool setupRingBuffers(VkContext* context) {
    int shmFds[2 + RING_POOL_ARRAY_LEN];
    shmFds[0] = ashmemCreateRegion("vt-server-ring", RingBuffer_getSHMemSize(SERVER_RING_BUFFER_SIZE));
    shmFds[1] = ashmemCreateRegion("vt-client-ring", RingBuffer_getSHMemSize(CLIENT_RING_BUFFER_SIZE));

    context->serverRing = RingBuffer_create(shmFds[0], SERVER_RING_BUFFER_SIZE);
    if (!context->serverRing) {
        close(shmFds[0]);
        close(shmFds[1]);
        return false;
    }

    context->clientRing = RingBuffer_create(shmFds[1], CLIENT_RING_BUFFER_SIZE);
    if (!context->clientRing) {
        RingBuffer_free(context->serverRing);
        context->serverRing = NULL;
        close(shmFds[0]);
        close(shmFds[1]);
        return false;
    }

    for (int i = 0; i < RING_POOL_ARRAY_LEN; i++) {
        shmFds[2+i] = ashmemCreateRegion("vt-ring-pool", RingBuffer_getSHMemSize(RING_POOL_BUFFER_SIZE));
        context->ringPool[i].ring = RingBuffer_create(shmFds[2+i], RING_POOL_BUFFER_SIZE);
        if (!context->ringPool[i].ring) {
            RingBuffer_free(context->serverRing);
            context->serverRing = NULL;
            RingBuffer_free(context->clientRing);
            context->clientRing = NULL;
            for (int j = 0; j < i; j++) {
                RingBuffer_free(context->ringPool[j].ring);
                context->ringPool[j].ring = NULL;
            }
            for (int j = 0; j < 2 + i + 1; j++) close(shmFds[j]);
            return false;
        }
        context->ringPool[i].ring->useSemaphores = true;
        context->ringPool[i].acquired = false;
    }

    int result = send_fds(context->clientFd, shmFds, ARRAY_SIZE(shmFds), NULL, 0);
    for (int i = 0; i < ARRAY_SIZE(shmFds); i++) close(shmFds[i]);
    if (result < 0) return false;

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, REQUEST_HANDLER_THREAD_STACK_SIZE);

    int res = pthread_create(&context->requestHandlerThread, &attr, requestHandlerThread, context);
    pthread_attr_destroy(&attr);

    if (res != 0) {
        context->requestHandlerThread = 0;
        return false;
    }
    return true;
}

VkContext* createVkContext(JNIEnv* env, jobject obj, int clientFd, jobject options) {
    jobjectArray exposedDeviceExtensions = getJFieldByName(env, options, "exposedDeviceExtensions", JSIGNATURE_ARRAY_STRING).l;

    VkContext* context = calloc(1, sizeof(VkContext));
    trackContext(context);
    context->clientFd = clientFd;
    context->vkMaxVersion = getJFieldByName(env, options, "vkMaxVersion", "I").i;
    context->maxDeviceMemory = getJFieldByName(env, options, "maxDeviceMemory", "S").s;
    context->imageCacheSize = getJFieldByName(env, options, "imageCacheSize", "S").s;
    context->resourceMemoryType = getJFieldByName(env, options, "resourceMemoryType", "B").b;
    context->fristonerrWrapper = getJFieldByName(env, options, "fristoneWrapper", "Z").z;
    context->presentMode = getJFieldByName(env, options, "presentMode", "B").b;
    context->exposedDeviceExtensions = jstringArrayToCharArray(env, exposedDeviceExtensions);
    context->maxFramerate = getJFieldByName(env, options, "maxFramerate", "S").s;
    context->asyncPipelineCreation = getJFieldByName(env, options, "asyncPipelineCreation", "Z").b;

    if (context->maxFramerate > 0) context->presentMode = indexOfPresentMode(VK_PRESENT_MODE_FIFO_KHR);
    if (context->presentMode == indexOfPresentMode(VK_PRESENT_MODE_FIFO_KHR) && context->maxFramerate == 0) {
        context->maxFramerate = 60;
    }

    pthread_mutex_init(&context->extraDataRequestsMutex, NULL);
    pthread_mutex_init(&context->asyncPipelineManager.pendingPipelinesMutex, NULL);

    mp_init(&context->memoryPool, MEMORY_POOL_MAX_SIZE);
    context->threadPool = ThreadPool_init(THREAD_POOL_NUM_THREADS);

    (*env)->GetJavaVM(env, &context->jmethods.jvm);
    context->jmethods.obj = (*env)->NewGlobalRef(env, obj);

    if (!setupRingBuffers(context)) {
        destroyVkContext(env, context);
        return NULL;
    }

    return context;
}

void destroyVkContext(JNIEnv* env, VkContext* context) {
    if (!context) return;

    // A context that is not on the live list has already been torn down. Touching
    // it would mean reading freed memory to decide what to free, so bail out
    // before anything here can trip over a destroyed mutex or thread.
    if (!untrackContext(context)) return;

    context->status = VK_ERROR_DEVICE_LOST;

    if (context->requestHandlerThread) {
        if (context->serverRing) RingBuffer_setStatus(context->serverRing, RING_STATUS_EXIT);
        if (context->clientRing) RingBuffer_setStatus(context->clientRing, RING_STATUS_EXIT);

        for (int i = 0; i < RING_POOL_ARRAY_LEN; i++) {
            if (context->ringPool[i].ring) RingBuffer_setStatus(context->ringPool[i].ring, RING_STATUS_EXIT);
        }

        pthread_join(context->requestHandlerThread, NULL);
        context->requestHandlerThread = 0;
    }

    if (context->threadPool) {
        ThreadPool_destroy(context->threadPool);
        context->threadPool = NULL;
    }

    RingBuffer_free(context->serverRing);
    context->serverRing = NULL;
    RingBuffer_free(context->clientRing);
    context->clientRing = NULL;

    for (int i = 0; i < RING_POOL_ARRAY_LEN; i++) {
        RingBuffer_free(context->ringPool[i].ring);
        context->ringPool[i].ring = NULL;
    }

    if (context->jmethods.obj) {
        (*env)->DeleteGlobalRef(env, context->jmethods.obj);
        context->jmethods.obj = NULL;
    }

    context->graphicsQueueIndex = 0;

    if (context->textureDecoder) {
        TextureDecoder_destroy(context->textureDecoder);
        context->textureDecoder = NULL;
    }

    ArrayList_free(context->exposedDeviceExtensions, true);
    context->exposedDeviceExtensions = NULL;

    ArrayList_free(context->disabledDeviceExtensions, true);
    context->disabledDeviceExtensions = NULL;

    ArrayList_free(&context->extraDataRequests, true);
    pthread_mutex_destroy(&context->extraDataRequestsMutex);

    AsyncPipelineManager_destroy(&context->asyncPipelineManager);

    MEMFREE(context->memoryPool.data);
    free(context);
}

bool handleExtraDataRequest(VkContext* context, uint16_t requestId, int requestLength) {
    void* data = NULL;
    if (requestLength > 0) {
        data = calloc(requestLength, 1);
        int bytesRead = sock_read(context->clientFd, data, requestLength);
        if (bytesRead != requestLength) return false;
    }

    ExtraDataRequest* extraDataRequest = calloc(1, sizeof(ExtraDataRequest));
    extraDataRequest->requestId = requestId;
    extraDataRequest->size = requestLength;
    extraDataRequest->data = data;

    pthread_mutex_lock(&context->extraDataRequestsMutex);
    ArrayList_add(&context->extraDataRequests, extraDataRequest);
    pthread_mutex_unlock(&context->extraDataRequestsMutex);
    return true;
}