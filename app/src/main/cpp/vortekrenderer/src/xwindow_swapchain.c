#include "xwindow_swapchain.h"
#include "vulkan_helper.h"
#include "time_utils.h"
#include <string.h>

#define IMG_MIN(a, b) ((a) < (b) ? (a) : (b))

extern DeviceMemoryInfo deviceMemoryInfo;

typedef struct AcquireNextImageRequest {
    RingBuffer* responseRing;
    VkContext* context;
    XWindowSwapchain* swapchain;
    uint64_t timeout;
    VkSemaphore signalSemaphore;
    VkFence fence;
    bool outOfDate;
} AcquireNextImageRequest;

typedef struct SetIdleImageRequest {
    XWindowSwapchain* swapchain;
    uint8_t imageIndex;
    uint16_t maxFramerate;
} SetIdleImageRequest;

const VkPresentModeKHR supportedPresentModes[4] = {
    VK_PRESENT_MODE_IMMEDIATE_KHR,
    VK_PRESENT_MODE_MAILBOX_KHR,
    VK_PRESENT_MODE_FIFO_KHR,
    VK_PRESENT_MODE_FIFO_RELAXED_KHR
};

void getWindowSize(JMethods* jmethods, int windowId, short* outSize) {
    outSize[0] = (*jmethods->env)->CallShortMethod(jmethods->env, jmethods->obj, jmethods->getWindowWidth, windowId);
    outSize[1] = (*jmethods->env)->CallShortMethod(jmethods->env, jmethods->obj, jmethods->getWindowHeight, windowId);
}

static AHardwareBuffer* getWindowHardwareBuffer(JMethods* jmethods, int windowId, jboolean useHALPixelFormatBGRA8888) {
    jlong hardwareBufferPtr = (*jmethods->env)->CallLongMethod(jmethods->env, jmethods->obj, jmethods->getWindowHardwareBuffer, windowId, useHALPixelFormatBGRA8888);
    return (AHardwareBuffer*)hardwareBufferPtr;
}

// Mesa PanVK builds that depend on the vendor gralloc mapper refuse to import
// an app-owned AHB when that mapper is unreachable (MTK), and their kbase
// dma-buf path cannot size gralloc fds that reject SEEK_END. Render into a
// driver-owned linear image instead and copy it into the window AHB when the
// guest presents.
static VkResult createCpuCopyWindowImage(XWindowSwapchain* swapchain, VkFormat imageFormat, VkImageUsageFlags imageUsage) {
    VkImageCreateInfo imageInfo = {0};
    imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imageInfo.flags = 0;
    imageInfo.pNext = NULL;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = imageFormat;
    imageInfo.extent.width = swapchain->imageSize[0];
    imageInfo.extent.height = swapchain->imageSize[1];
    imageInfo.extent.depth = 1;
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_LINEAR;
    imageInfo.usage = imageUsage | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkResult result = swapchain->wrapper->vkCreateImage(swapchain->device, &imageInfo, NULL, &swapchain->windowImage);
    if (result != VK_SUCCESS) {
        println("vortek: swapchain CPU-copy vkCreateImage failed result=%d", result);
        return result;
    }

    VkMemoryRequirements memReqs;
    swapchain->wrapper->vkGetImageMemoryRequirements(swapchain->device, swapchain->windowImage, &memReqs);

    uint32_t memoryTypeIndex = MEMORY_TYPE_INDEX_INVALID;
    uint32_t bestScore = 0;
    for (uint32_t i = 0; i < (uint32_t)deviceMemoryInfo.memoryTypeCount; i++) {
        if (!(memReqs.memoryTypeBits & (1u << i))) continue;
        VkMemoryPropertyFlags flags = getMemoryPropertyFlags(i);
        if (!(flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) continue;
        uint32_t score = 1;
        if (flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) score += 2;
        if (flags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) score += 4;
        if (score > bestScore) {
            bestScore = score;
            memoryTypeIndex = i;
        }
    }
    if (memoryTypeIndex == MEMORY_TYPE_INDEX_INVALID) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    VkMemoryAllocateInfo allocInfo = {0};
    allocInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    allocInfo.allocationSize = memReqs.size;
    allocInfo.memoryTypeIndex = memoryTypeIndex;
    result = swapchain->wrapper->vkAllocateMemory(swapchain->device, &allocInfo, NULL, &swapchain->windowMemory);
    if (result != VK_SUCCESS) {
        return result;
    }

    result = swapchain->wrapper->vkBindImageMemory(swapchain->device, swapchain->windowImage, swapchain->windowMemory, 0);
    if (result != VK_SUCCESS) {
        return result;
    }

    void* mappedPtr = NULL;
    result = swapchain->wrapper->vkMapMemory(swapchain->device, swapchain->windowMemory, 0, memReqs.size, 0, &mappedPtr);
    if (result != VK_SUCCESS || !mappedPtr) {
        return result != VK_SUCCESS ? result : VK_ERROR_INITIALIZATION_FAILED;
    }

    VkImageSubresource subresource = {0};
    subresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    VkSubresourceLayout layout = {0};
    swapchain->wrapper->vkGetImageSubresourceLayout(swapchain->device, swapchain->windowImage, &subresource, &layout);

    swapchain->cpuCopy = true;
    swapchain->cpuCopyMappedPtr = mappedPtr;
    swapchain->cpuCopyLayout = layout;
    println("vortek: swapchain using CPU-copy window path (rowPitch=%llu)",
            (unsigned long long)layout.rowPitch);
    return VK_SUCCESS;
}

static VkResult createWindowImage(XWindowSwapchain* swapchain, VkFormat imageFormat, VkImageUsageFlags imageUsage, bool cpuCopyFallback) {
    jboolean useHALPixelFormatBGRA8888 = imageFormat == VK_FORMAT_B8G8R8A8_UNORM || imageFormat == VK_FORMAT_B8G8R8A8_SRGB;
    AHardwareBuffer* hardwareBuffer = getWindowHardwareBuffer(swapchain->jmethods, swapchain->windowId, useHALPixelFormatBGRA8888);
    if (!hardwareBuffer) {
        println("vortek: swapchain window=%d has no AHardwareBuffer", swapchain->windowId);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    swapchain->hardwareBuffer = hardwareBuffer;

    AHardwareBuffer_Desc ahbDesc = {0};
    AHardwareBuffer_describe(hardwareBuffer, &ahbDesc);
    swapchain->imageSize[0] = ahbDesc.width;
    swapchain->imageSize[1] = ahbDesc.height;

    VkExternalFormatANDROID externalFormatAndroid = {0};
    externalFormatAndroid.sType = VK_STRUCTURE_TYPE_EXTERNAL_FORMAT_ANDROID;
    externalFormatAndroid.externalFormat = 0;

    VkExternalMemoryImageCreateInfo externalMemoryImageInfo = {0};
    externalMemoryImageInfo.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    externalMemoryImageInfo.pNext = &externalFormatAndroid;
    externalMemoryImageInfo.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

    BITMASK_UNSET(imageUsage, VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
    BITMASK_SET(imageUsage, VK_IMAGE_USAGE_TRANSFER_DST_BIT);

    VkImageCreateInfo imageInfo = {0};
    imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imageInfo.pNext = &externalMemoryImageInfo;
    imageInfo.flags = VK_IMAGE_CREATE_ALIAS_BIT;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = imageFormat;
    imageInfo.extent.width = swapchain->imageSize[0];
    imageInfo.extent.height = swapchain->imageSize[1];
    imageInfo.extent.depth = 1;
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = imageUsage;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkResult result;
    result = swapchain->wrapper->vkCreateImage(swapchain->device, &imageInfo, NULL, &swapchain->windowImage);
    if (result != VK_SUCCESS) {
        println("vortek: swapchain vkCreateImage failed result=%d format=%d %ux%u usage=0x%x",
                result, imageFormat, imageInfo.extent.width, imageInfo.extent.height, imageUsage);
        return result;
    }

    VkAndroidHardwareBufferPropertiesANDROID ahbProperties = {0};
    ahbProperties.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
    result = swapchain->wrapper->vkGetAndroidHardwareBufferPropertiesANDROID(swapchain->device, hardwareBuffer, &ahbProperties);
    if (result != VK_SUCCESS) {
        println("vortek: swapchain AHB properties query failed result=%d", result);
        return result;
    }

    VkImportAndroidHardwareBufferInfoANDROID memoryImportInfo = {0};
    memoryImportInfo.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
    memoryImportInfo.buffer = hardwareBuffer;

    VkMemoryDedicatedAllocateInfo memoryDedicatedInfo = {0};
    memoryDedicatedInfo.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
    memoryDedicatedInfo.pNext = &memoryImportInfo;
    memoryDedicatedInfo.image = swapchain->windowImage;
    memoryDedicatedInfo.buffer = VK_NULL_HANDLE;

    VkMemoryAllocateInfo memoryInfo = {0};
    memoryInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    memoryInfo.pNext = &memoryDedicatedInfo;
    memoryInfo.allocationSize = ahbProperties.allocationSize;

    // Some imports (PanVK's gralloc path in particular) only accept certain
    // types from the reported bits, and strict drivers reject the rest with
    // VK_ERROR_INVALID_EXTERNAL_HANDLE instead of failing the properties
    // query. Try DEVICE_LOCAL first, then every other reported type.
    uint32_t preferredType = getMemoryTypeIndex(ahbProperties.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    uint32_t candidates[32];
    int candidateCount = 0;
    uint32_t maxMemoryTypes = (uint32_t)deviceMemoryInfo.memoryTypeCount;
    if (maxMemoryTypes > 32) maxMemoryTypes = 32;
    if (preferredType != MEMORY_TYPE_INDEX_INVALID && preferredType < maxMemoryTypes)
        candidates[candidateCount++] = preferredType;
    for (uint32_t i = 0; i < maxMemoryTypes; i++) {
        if (!(ahbProperties.memoryTypeBits & (1u << i))) continue;
        if (i == preferredType) continue;
        candidates[candidateCount++] = i;
    }
    if (candidateCount == 0) return VK_ERROR_INITIALIZATION_FAILED;

    result = VK_ERROR_INITIALIZATION_FAILED;
    for (int i = 0; i < candidateCount; i++) {
        memoryInfo.memoryTypeIndex = candidates[i];
        result = swapchain->wrapper->vkAllocateMemory(swapchain->device, &memoryInfo, NULL, &swapchain->windowMemory);
        if (result == VK_SUCCESS) break;
        println("vortek: swapchain AHB vkAllocateMemory type=%u failed result=%d",
                candidates[i], result);
    }
    if (result != VK_SUCCESS) {
        println("vortek: swapchain AHB import failed for all types bits=0x%x result=%d",
                ahbProperties.memoryTypeBits, result);
        if (cpuCopyFallback) {
            // PanVK could not import the AHB (mapper/dma-buf limits); use a
            // driver-owned image and present through a CPU copy instead.
            swapchain->wrapper->vkDestroyImage(swapchain->device, swapchain->windowImage, NULL);
            swapchain->windowImage = VK_NULL_HANDLE;
            return createCpuCopyWindowImage(swapchain, imageFormat, imageUsage);
        }
        return result;
    }

    result = swapchain->wrapper->vkBindImageMemory(swapchain->device, swapchain->windowImage, swapchain->windowMemory, 0);
    if (result != VK_SUCCESS) {
        println("vortek: swapchain AHB vkBindImageMemory failed result=%d", result);
        swapchain->wrapper->vkFreeMemory(swapchain->device, swapchain->windowMemory, NULL);
        swapchain->windowMemory = VK_NULL_HANDLE;
        if (cpuCopyFallback) {
            swapchain->wrapper->vkDestroyImage(swapchain->device, swapchain->windowImage, NULL);
            swapchain->windowImage = VK_NULL_HANDLE;
            return createCpuCopyWindowImage(swapchain, imageFormat, imageUsage);
        }
        return result;
    }
    return VK_SUCCESS;
}

static VkResult createOffscreenImage(XWindowSwapchain* swapchain, XWindowSwapchain_Image* swapchainImage, VkFormat imageFormat, VkImageUsageFlags imageUsage) {
    BITMASK_UNSET(imageUsage, VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    BITMASK_SET(imageUsage, VK_IMAGE_USAGE_TRANSFER_SRC_BIT);

    VkImageCreateInfo imageInfo = {0};
    imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imageInfo.flags = VK_IMAGE_CREATE_ALIAS_BIT;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = imageFormat;
    imageInfo.extent.width = swapchain->imageSize[0];
    imageInfo.extent.height = swapchain->imageSize[1];
    imageInfo.extent.depth = 1;
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = imageUsage;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkResult result;
    result = swapchain->wrapper->vkCreateImage(swapchain->device, &imageInfo, NULL, &swapchainImage->image);
    if (result != VK_SUCCESS) return result;

    VkMemoryRequirements memReqs;
    swapchain->wrapper->vkGetImageMemoryRequirements(swapchain->device, swapchainImage->image, &memReqs);

    uint32_t memoryTypeIndex = getMemoryTypeIndex(memReqs.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (memoryTypeIndex == MEMORY_TYPE_INDEX_INVALID) {
        // No DEVICE_LOCAL type reported for this image; take any type the
        // allocation accepts instead of passing UINT32_MAX to vkAllocateMemory.
        for (uint32_t i = 0; i < (uint32_t)deviceMemoryInfo.memoryTypeCount && i < 32; i++) {
            if (memReqs.memoryTypeBits & (1u << i)) {
                memoryTypeIndex = i;
                break;
            }
        }
    }
    if (memoryTypeIndex == MEMORY_TYPE_INDEX_INVALID) {
        println("vortek: offscreen image has no usable memory type (bits=0x%x)", memReqs.memoryTypeBits);
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    VkMemoryAllocateInfo memoryInfo = {0};
    memoryInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    memoryInfo.allocationSize = memReqs.size;
    memoryInfo.memoryTypeIndex = memoryTypeIndex;

    result = swapchain->wrapper->vkAllocateMemory(swapchain->device, &memoryInfo, NULL, &swapchainImage->memory);
    if (result != VK_SUCCESS) return result;

    result = swapchain->wrapper->vkBindImageMemory(swapchain->device, swapchainImage->image, swapchainImage->memory, 0);
    if (result != VK_SUCCESS) return result;

    VkFenceCreateInfo fenceInfo = {0};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    result = swapchain->wrapper->vkCreateFence(swapchain->device, &fenceInfo, NULL, &swapchainImage->fence);
    return result;
}

int getMinImageCountForPresentMode(VkPresentModeKHR presentMode) {
    if (presentMode == VK_PRESENT_MODE_IMMEDIATE_KHR)
        return 1;
    else if (presentMode == VK_PRESENT_MODE_MAILBOX_KHR)
        return 3;
    else
        return 2;
}

int indexOfPresentMode(VkPresentModeKHR presentMode) {
    for (int i = 0; i < ARRAY_SIZE(supportedPresentModes); i++) {
        if (supportedPresentModes[i] == presentMode) return i;
    }
    return -1;
}

static VkResult createCopyCommandBuffers(XWindowSwapchain* swapchain, uint32_t graphicsQueueIndex) {
    VkCommandPoolCreateInfo commandPoolInfo = {0};
    commandPoolInfo.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    commandPoolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    commandPoolInfo.queueFamilyIndex = graphicsQueueIndex;

    VkResult result = swapchain->wrapper->vkCreateCommandPool(swapchain->device, &commandPoolInfo, NULL, &swapchain->commandPool);
    if (result != VK_SUCCESS) return result;

    VkCommandBufferAllocateInfo commandBufferInfo = {0};
    commandBufferInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    commandBufferInfo.commandPool = swapchain->commandPool;
    commandBufferInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    commandBufferInfo.commandBufferCount = swapchain->imageCount;

    swapchain->commandBuffers = calloc(swapchain->imageCount, sizeof(VkCommandBuffer));
    if (!swapchain->commandBuffers) return VK_ERROR_OUT_OF_HOST_MEMORY;
    result = swapchain->wrapper->vkAllocateCommandBuffers(swapchain->device, &commandBufferInfo, swapchain->commandBuffers);
    if (result != VK_SUCCESS) {
        // The pool owns nothing for a failed allocation; freeing a zeroed
        // array of VK_NULL_HANDLEs in destroy() would be invalid usage.
        free(swapchain->commandBuffers);
        swapchain->commandBuffers = NULL;
    }
    return result;
}

static void setIdleImageThread(void* param) {
    SetIdleImageRequest* req = param;

    XWindowSwapchain_Image* swapchainImage = &req->swapchain->images[req->imageIndex];
    const uint64_t timeout = 100000000;
    req->swapchain->wrapper->vkWaitForFences(req->swapchain->device, 1, &swapchainImage->fence, VK_TRUE, timeout);

    uint64_t frameTime = NSEC_PER_SEC / req->maxFramerate;
    uint64_t now = nanoTime();

    uint64_t lastIdleTime = req->swapchain->lastIdleTime > 0 ? req->swapchain->lastIdleTime : now;
    lastIdleTime = lastIdleTime <= (now - frameTime) ? now + frameTime : lastIdleTime + frameTime;
    uint64_t delayNanos = lastIdleTime - now;
    req->swapchain->lastIdleTime = lastIdleTime;

    struct timespec ts = {.tv_sec = 0, .tv_nsec = delayNanos};
    nanosleep(&ts, NULL);

    swapchainImage->acquired = false;
    free(req);
}

VkSurfaceFormatKHR* getSurfaceFormats(uint32_t* formatCount, bool preferRgbaOnly) {
    // On Mali/PanVK only 8-bit RGBA is advertised. A BGRA swapchain makes the
    // window AHardwareBuffer use HAL_PIXEL_FORMAT_BGRA_8888 (AHB format 5),
    // which the Mali EGL/gralloc path accepts but samples as pure black: the
    // Vulkan image contains the rendered frame, yet the GL compositor reads
    // zeros. AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM (format 1) is sampleable, so
    // let DXVK pick it and convert its BGRA back buffer in the presenter blit.
    // Other drivers keep the original BGRA-first list.
    static const VkFormat maliFormats[] = {VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_SRGB};
    static const VkFormat defaultFormats[] = {VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_B8G8R8A8_SRGB, VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_SRGB};
    const VkFormat* supportedFormats = preferRgbaOnly ? maliFormats : defaultFormats;
    int supportedFormatCount = preferRgbaOnly ? (int)ARRAY_SIZE(maliFormats) : (int)ARRAY_SIZE(defaultFormats);
    VkSurfaceFormatKHR* surfaceFormats = calloc(supportedFormatCount, sizeof(VkSurfaceFormatKHR));
    if (!surfaceFormats) {
        if (formatCount) *formatCount = 0;
        return NULL;
    }

    if (formatCount) *formatCount = supportedFormatCount;

    for (int i = 0; i < supportedFormatCount; i++) {
        surfaceFormats[i].format = supportedFormats[i];
        surfaceFormats[i].colorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
    }

    return surfaceFormats;
}

XWindowSwapchain* XWindowSwapchain_create(VkDevice device, VulkanWrapper* wrapper, uint32_t graphicsQueueIndex, VkSwapchainCreateInfoKHR* swapchainInfo, JMethods* jmethods, int windowId, bool cpuCopyFallback) {
    XWindowSwapchain* swapchain = calloc(1, sizeof(XWindowSwapchain));
    swapchain->wrapper = wrapper;
    swapchain->device = device;
    swapchain->windowId = windowId;
    swapchain->presentMode = swapchainInfo->presentMode;
    swapchain->imageCount = swapchainInfo->minImageCount;
    if (swapchain->imageCount <= 0) {
        free(swapchain);
        return NULL;
    }
    swapchain->images = calloc(swapchain->imageCount, sizeof(XWindowSwapchain_Image));
    if (!swapchain->images) {
        free(swapchain);
        return NULL;
    }
    swapchain->jmethods = jmethods;
    getWindowSize(swapchain->jmethods, windowId, swapchain->windowSize);

    // DXVK takes the swapchain extent from the surface capabilities and uses
    // it as the back buffer size, while the images here are backed by the
    // window AHB. Wine can report an X window size that is out of sync with
    // the Win32 client rect (title bar offsets, fullscreen transition, or the
    // hidden 1x1 window used before a mode change), so an extent mismatch
    // makes every present invisible. Resize the X window to the requested
    // extent so the AHB matches the swapchain. PanVK keeps its own CPU-copy
    // path and must not be affected.
    if (!cpuCopyFallback && swapchainInfo->imageExtent.width > 0 && swapchainInfo->imageExtent.height > 0 &&
        ((short)swapchainInfo->imageExtent.width != swapchain->windowSize[0] ||
         (short)swapchainInfo->imageExtent.height != swapchain->windowSize[1])) {
        short oldWindowSize[2] = {swapchain->windowSize[0], swapchain->windowSize[1]};
        (*jmethods->env)->CallBooleanMethod(jmethods->env, jmethods->obj, jmethods->resizeWindow,
                                            windowId, (jint)swapchainInfo->imageExtent.width,
                                            (jint)swapchainInfo->imageExtent.height);
        if ((*jmethods->env)->ExceptionCheck(jmethods->env)) (*jmethods->env)->ExceptionClear(jmethods->env);
        getWindowSize(jmethods, windowId, swapchain->windowSize);
        println("vortek: swapchain window=%d resize %dx%d -> %dx%d (requested %ux%u)",
                windowId, oldWindowSize[0], oldWindowSize[1],
                swapchain->windowSize[0], swapchain->windowSize[1],
                swapchainInfo->imageExtent.width, swapchainInfo->imageExtent.height);
    }
    println("vortek: swapchain window=%d format=%d extent=%ux%u window=%dx%d images=%d usage=0x%x presentMode=%d",
            windowId, swapchainInfo->imageFormat, swapchainInfo->imageExtent.width, swapchainInfo->imageExtent.height,
            swapchain->windowSize[0], swapchain->windowSize[1],
            swapchain->imageCount, swapchainInfo->imageUsage, (int)swapchainInfo->presentMode);

    if (createWindowImage(swapchain, swapchainInfo->imageFormat, swapchainInfo->imageUsage, cpuCopyFallback) != VK_SUCCESS) goto error;
    if (createCopyCommandBuffers(swapchain, graphicsQueueIndex) != VK_SUCCESS) goto error;

    for (int i = 0; i < swapchain->imageCount; i++) {
        if (swapchain->presentMode != VK_PRESENT_MODE_IMMEDIATE_KHR) {
            VkResult result = createOffscreenImage(swapchain, &swapchain->images[i], swapchainInfo->imageFormat, swapchainInfo->imageUsage);
            if (result != VK_SUCCESS) goto error;
        }
        else {
            swapchain->images[i].image = swapchain->windowImage;
            swapchain->images[i].memory = swapchain->windowMemory;
        }
    }

    swapchain->wrapper->vkGetDeviceQueue(device, graphicsQueueIndex, 0, &swapchain->queue);

    {
        VkCommandBufferAllocateInfo presentCbInfo = {0};
        presentCbInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        presentCbInfo.commandPool = swapchain->commandPool;
        presentCbInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        presentCbInfo.commandBufferCount = 1;
        if (swapchain->wrapper->vkAllocateCommandBuffers(swapchain->device, &presentCbInfo, &swapchain->presentCommandBuffer) != VK_SUCCESS) goto error;

        VkFenceCreateInfo presentFenceInfo = {0};
        presentFenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        presentFenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT;
        if (swapchain->wrapper->vkCreateFence(swapchain->device, &presentFenceInfo, NULL, &swapchain->presentFence) != VK_SUCCESS) goto error;
    }

    if (jmethods->getPresentIntervalMs) {
        jint intervalMs = (*jmethods->env)->CallIntMethod(jmethods->env, jmethods->obj, jmethods->getPresentIntervalMs);
        if ((*jmethods->env)->ExceptionCheck(jmethods->env)) (*jmethods->env)->ExceptionClear(jmethods->env);
        if (intervalMs > 0) swapchain->presentIntervalNs = (uint64_t)intervalMs * 1000000ull;
    }
    return swapchain;

error:
    XWindowSwapchain_destroy(device, swapchain);
    return NULL;
}

void XWindowSwapchain_destroy(VkDevice device, XWindowSwapchain* swapchain) {
    if (!swapchain) return;
    if (swapchain->cpuCopy && swapchain->windowMemory && swapchain->cpuCopyMappedPtr) {
        swapchain->wrapper->vkUnmapMemory(device, swapchain->windowMemory);
        swapchain->cpuCopyMappedPtr = NULL;
    }

    if (swapchain->windowImage) {
        swapchain->wrapper->vkDestroyImage(device, swapchain->windowImage, NULL);
        swapchain->windowImage = VK_NULL_HANDLE;
    }

    if (swapchain->windowMemory) {
        swapchain->wrapper->vkFreeMemory(device, swapchain->windowMemory, NULL);
        swapchain->windowMemory = VK_NULL_HANDLE;
    }

    if (swapchain->presentFence) {
        swapchain->wrapper->vkDestroyFence(device, swapchain->presentFence, NULL);
        swapchain->presentFence = VK_NULL_HANDLE;
    }

    if (swapchain->presentCommandBuffer) {
        swapchain->wrapper->vkFreeCommandBuffers(device, swapchain->commandPool, 1, &swapchain->presentCommandBuffer);
        swapchain->presentCommandBuffer = VK_NULL_HANDLE;
    }

    if (swapchain->commandBuffers) {
        swapchain->wrapper->vkFreeCommandBuffers(device, swapchain->commandPool, swapchain->imageCount, swapchain->commandBuffers);
        MEMFREE(swapchain->commandBuffers);
    }

    if (swapchain->commandPool) {
        swapchain->wrapper->vkDestroyCommandPool(device, swapchain->commandPool, NULL);
        swapchain->commandPool = NULL;
    }

    if (swapchain->images) {
        for (int i = 0; i < swapchain->imageCount; i++) {
            XWindowSwapchain_Image* swapchainImage = &swapchain->images[i];

            if (swapchain->presentMode != VK_PRESENT_MODE_IMMEDIATE_KHR) {
                if (swapchainImage->image) {
                    swapchain->wrapper->vkDestroyImage(device, swapchainImage->image, NULL);
                    swapchainImage->image = VK_NULL_HANDLE;
                }

                if (swapchainImage->memory) {
                    swapchain->wrapper->vkFreeMemory(device, swapchainImage->memory, NULL);
                    swapchainImage->memory = VK_NULL_HANDLE;
                }
            }

            if (swapchainImage->fence) {
                swapchain->wrapper->vkDestroyFence(device, swapchainImage->fence, NULL);
                swapchainImage->fence = VK_NULL_HANDLE;
            }
        }

        MEMFREE(swapchain->images);
    }
    MEMFREE(swapchain);
}

static void acquireNextImageThread(void* param) {
    AcquireNextImageRequest* req = param;
    VkResult result = VK_SUCCESS;
    uint64_t endTime = nanoTime() + req->timeout;

    int imageIndex = -1;
    uint32_t busyWaitIter = 0;
    while (req->context->status >= 0) {
        if (req->outOfDate) {
            result = VK_ERROR_OUT_OF_DATE_KHR;
            break;
        }

        for (int i = 0; i < req->swapchain->imageCount; i++) {
            XWindowSwapchain_Image* swapchainImage = &req->swapchain->images[i];
            if (!swapchainImage->acquired) {
                if (swapchainImage->fence) {
                    VkResult status = req->swapchain->wrapper->vkGetFenceStatus(req->swapchain->device, swapchainImage->fence);
                    if (status == VK_NOT_READY) continue;
                }
                swapchainImage->acquired = true;
                imageIndex = i;
                break;
            }
        }

        if (RingBuffer_hasStatus(req->context->clientRing, SWAPCHAIN_STATUS_SUBOPTIMAL)) {
            result = VK_SUBOPTIMAL_KHR;
            break;
        }

        if (imageIndex >= 0) break;

        if (req->timeout == 0) {
            result = VK_NOT_READY;
            break;
        }
        else if (req->timeout != UINT64_MAX) {
            uint64_t currentTime = nanoTime();
            if (currentTime > endTime) {
                result = VK_TIMEOUT;
                break;
            }
        }

        busyWaitIter = busyWait(busyWaitIter);
    }

    if (req->context->status < 0) result = req->context->status;

    if ((result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR || result == VK_ERROR_OUT_OF_DATE_KHR) && (req->signalSemaphore || req->fence)) {
        VkSubmitInfo submitInfo = {0};
        submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        if (req->signalSemaphore) {
            submitInfo.pSignalSemaphores = &req->signalSemaphore;
            submitInfo.signalSemaphoreCount = 1;
        }

        req->swapchain->wrapper->vkQueueSubmit(req->swapchain->queue, 1, &submitInfo, req->fence);
    }

    char outputBuffer[8];
    *(int*)(outputBuffer + 0) = result;
    *(int*)(outputBuffer + 4) = imageIndex;
    RingBuffer_write(req->responseRing, outputBuffer, sizeof(outputBuffer));
    free(req);
}

void XWindowSwapchain_acquireNextImage(XWindowSwapchain* swapchain, VkContext* context, uint64_t timeout, VkSemaphore signalSemaphore, VkFence fence, ringid_t ringId) {
    short windowSize[2];
    getWindowSize(swapchain->jmethods, swapchain->windowId, windowSize);

    bool outOfDate = false;
    if (swapchain->windowSize[0] != windowSize[0] || swapchain->windowSize[1] != windowSize[1]) {
        // DXVK 1.x only rebuilds its presenter on VK_ERROR_OUT_OF_DATE_KHR;
        // VK_ERROR_SURFACE_LOST_KHR is treated as a terminal error and leaves
        // the game presenting through a dead swapchain (guest crash in
        // Present). Capture the new size so the next acquire succeeds even if
        // the client ignores the status, and let DXVK recreate the swapchain.
        println("vortek: swapchain window=%d out-of-date %dx%d -> %dx%d",
                swapchain->windowId, swapchain->windowSize[0], swapchain->windowSize[1],
                windowSize[0], windowSize[1]);
        swapchain->windowSize[0] = windowSize[0];
        swapchain->windowSize[1] = windowSize[1];
        RingBuffer_setStatus(context->clientRing, SWAPCHAIN_STATUS_SUBOPTIMAL);
        outOfDate = true;
    }

    AcquireNextImageRequest* acquireNextImageRequest = calloc(1, sizeof(AcquireNextImageRequest));
    acquireNextImageRequest->responseRing = context->ringPool[ringId].ring;
    acquireNextImageRequest->context = context;
    acquireNextImageRequest->swapchain = swapchain;
    acquireNextImageRequest->signalSemaphore = signalSemaphore;
    acquireNextImageRequest->fence = fence;
    acquireNextImageRequest->timeout = timeout;
    acquireNextImageRequest->outOfDate = outOfDate;

    ThreadPool_run(context->threadPool, acquireNextImageThread, acquireNextImageRequest);
}

static void copyCpuImageToWindow(XWindowSwapchain* swapchain) {
    if (!swapchain->cpuCopyMappedPtr || !swapchain->hardwareBuffer) return;
    AHardwareBuffer_Desc desc = {0};
    AHardwareBuffer_describe(swapchain->hardwareBuffer, &desc);
    if (desc.layers != 1 || desc.stride <= 0) return;
    void* dst = NULL;
    if (AHardwareBuffer_lock(swapchain->hardwareBuffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &dst) != 0 || !dst)
        return;
    size_t dstPitch = (size_t)desc.stride * 4;
    size_t srcPitch = (size_t)swapchain->cpuCopyLayout.rowPitch;
    size_t width = IMG_MIN(dstPitch, srcPitch);
    size_t rows = IMG_MIN((size_t)desc.height, (size_t)swapchain->imageSize[1]);
    const uint8_t* src = (const uint8_t*)swapchain->cpuCopyMappedPtr + swapchain->cpuCopyLayout.offset;
    for (size_t y = 0; y < rows; y++)
        memcpy((uint8_t*)dst + y * dstPitch, src + y * srcPitch, width);
    AHardwareBuffer_unlock(swapchain->hardwareBuffer, NULL);
}

static void consumePresentWaitSemaphores(XWindowSwapchain* swapchain, VkSemaphore* waitSemaphores, uint32_t waitSemaphoreCount) {
    if (!waitSemaphoreCount || !swapchain->presentCommandBuffer || !swapchain->presentFence) return;

    VkResult waitResult = swapchain->wrapper->vkWaitForFences(swapchain->device, 1, &swapchain->presentFence, VK_TRUE, 100000000);
    if (waitResult != VK_SUCCESS) {
        // Do not reset a still-pending fence or re-record its command buffer:
        // both are invalid usage and turn a slow GPU into a lost device.
        println("vortek: consumePresentWaitSemaphores fence wait failed result=%d", waitResult);
        return;
    }
    swapchain->wrapper->vkResetFences(swapchain->device, 1, &swapchain->presentFence);

    VkCommandBufferBeginInfo beginInfo = {0};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (swapchain->wrapper->vkBeginCommandBuffer(swapchain->presentCommandBuffer, &beginInfo) != VK_SUCCESS) return;
    swapchain->wrapper->vkEndCommandBuffer(swapchain->presentCommandBuffer);

    VkPipelineStageFlags waitDstStageMask[waitSemaphoreCount];
    // The submitted command buffer only contains a transfer (vkCmdCopyImage)
    // or nothing at all, and transfer is not part of the graphics pipeline:
    // waiting at COLOR_ATTACHMENT_OUTPUT does not block the copy, so it could
    // read the guest image before the render finish semaphore is signaled.
    for (uint32_t i = 0; i < waitSemaphoreCount; i++) waitDstStageMask[i] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;

    VkSubmitInfo submitInfo = {0};
    submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submitInfo.commandBufferCount = 1;
    submitInfo.pCommandBuffers = &swapchain->presentCommandBuffer;
    submitInfo.waitSemaphoreCount = waitSemaphoreCount;
    submitInfo.pWaitSemaphores = waitSemaphores;
    submitInfo.pWaitDstStageMask = waitDstStageMask;
    swapchain->wrapper->vkQueueSubmit(swapchain->queue, 1, &submitInfo, swapchain->presentFence);
}

void XWindowSwapchain_presentImage(XWindowSwapchain* swapchain, VkContext* context, uint32_t imageIndex, VkSemaphore* waitSemaphores, uint32_t waitSemaphoreCount) {
    if (!swapchain || !swapchain->images || imageIndex >= (uint32_t)swapchain->imageCount) return;

    if (swapchain->presentMode == VK_PRESENT_MODE_IMMEDIATE_KHR) {
        if (swapchain->cpuCopy) {
            // The CPU-mapped window image is read directly; wait for the guest
            // render work behind the present semaphores before reading it so
            // the copy cannot race the GPU.
            consumePresentWaitSemaphores(swapchain, waitSemaphores, waitSemaphoreCount);
            if (waitSemaphoreCount > 0 && swapchain->presentFence) {
                if (swapchain->wrapper->vkWaitForFences(swapchain->device, 1, &swapchain->presentFence, VK_TRUE, 100000000) != VK_SUCCESS) {
                    swapchain->images[imageIndex].acquired = false;
                    return;
                }
            }
            copyCpuImageToWindow(swapchain);
        }
        (*swapchain->jmethods->env)->CallVoidMethod(swapchain->jmethods->env, swapchain->jmethods->obj,
                                                    swapchain->jmethods->updateWindowContent, swapchain->windowId);
        swapchain->images[imageIndex].acquired = false;
        return;
    }

    XWindowSwapchain_Image* swapchainImage = &swapchain->images[imageIndex];
    VkCommandBuffer commandBuffer = swapchain->commandBuffers[imageIndex];

    // MAILBOX semantics allow dropping presented frames. At guest present
    // rates far above the panel rate (TestD3D runs uncapped), copying every
    // frame into the single window AHB means the GL compositor routinely
    // samples the AHB while the next copy is writing it: the sampled
    // EGLImage has no sync against this queue, so those frames show
    // black/torn bands. Drop presents that arrive inside one display
    // interval of the last copy so the notified frame stays stable until
    // the compositor has had a vsync to consume it.
    if (swapchain->presentMode == VK_PRESENT_MODE_MAILBOX_KHR) {
        uint64_t now = nanoTime();
        uint64_t interval = swapchain->presentIntervalNs ? swapchain->presentIntervalNs : 18000000ull;
        if (swapchain->lastPresentTime && now - swapchain->lastPresentTime < interval) {
            // Dropping the frame must still consume the present wait
            // semaphores: leaving them signalled corrupts the guest
            // semaphore pool, and the next copy would then read the
            // offscreen image while the guest is still rendering into it.
            consumePresentWaitSemaphores(swapchain, waitSemaphores, waitSemaphoreCount);
            swapchainImage->acquired = false;
            return;
        }
        swapchain->lastPresentTime = now;
    }

    // The previous copy into this image may still be executing on the GPU
    // (MAILBOX re-acquires the same image immediately, and its command buffer
    // and fence are per-image). Re-recording a pending command buffer or
    // submitting with an already-signaled fence is invalid usage: tolerant
    // drivers absorb it, the Mali proprietary driver faults the device
    // (VK_ERROR_DEVICE_LOST on the next submit). Wait for the prior copy to
    // retire, then reset the fence so this submit can signal it again.
    VkResult fenceWaitResult = swapchain->wrapper->vkWaitForFences(swapchain->device, 1, &swapchainImage->fence, VK_TRUE, 1000000000);
    if (fenceWaitResult != VK_SUCCESS) {
        println("vortek: swapchain present fence wait failed result=%d", fenceWaitResult);
        swapchainImage->acquired = false;
        return;
    }
    swapchain->wrapper->vkResetFences(swapchain->device, 1, &swapchainImage->fence);

    VkCommandBufferBeginInfo beginInfo = {0};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    swapchain->wrapper->vkBeginCommandBuffer(commandBuffer, &beginInfo);

    VkImageCopy region = {0};
    region.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.srcSubresource.layerCount = 1;
    region.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.dstSubresource.layerCount = 1;
    region.extent.width = swapchain->imageSize[0];
    region.extent.height = swapchain->imageSize[1];
    region.extent.depth = 1;

    swapchain->wrapper->vkCmdCopyImage(commandBuffer, swapchainImage->image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, swapchain->windowImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
    swapchain->wrapper->vkEndCommandBuffer(commandBuffer);

    VkSubmitInfo submitInfo = {0};
    submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submitInfo.commandBufferCount = 1;
    submitInfo.pCommandBuffers = &commandBuffer;
    submitInfo.waitSemaphoreCount = waitSemaphoreCount;
    submitInfo.pWaitSemaphores = waitSemaphores;

    VkPipelineStageFlags waitDstStageMask[waitSemaphoreCount];
    if (waitSemaphoreCount > 0) {
        // The command buffer performs a transfer copy, not graphics work;
        // COLOR_ATTACHMENT_OUTPUT would not synchronize vkCmdCopyImage.
        for (int i = 0; i < waitSemaphoreCount; i++) waitDstStageMask[i] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        submitInfo.pWaitDstStageMask = waitDstStageMask;
    }

    swapchain->wrapper->vkQueueSubmit(swapchain->queue, 1, &submitInfo, swapchainImage->fence);

    if (swapchain->cpuCopy) {
        // The window image is a CPU-mapped linear image: wait for the GPU
        // copy to land, then mirror it into the window AHB for updateWindowContent.
        swapchain->wrapper->vkWaitForFences(swapchain->device, 1, &swapchainImage->fence, VK_TRUE, 100000000);
        copyCpuImageToWindow(swapchain);
    }
    else {
        // The GL compositor (and SurfaceFlinger in Native Rendering mode)
        // samples the window AHB through an EGLImage with no implicit sync
        // against this Vulkan queue: updateWindowContent must not fire
        // until the copy has actually landed, or the sampler reads tiles
        // the copy has not flushed yet (intermittent black/torn bands,
        // worst on PanVK where the copy writes AFBC tiles progressively).
        swapchain->wrapper->vkWaitForFences(swapchain->device, 1, &swapchainImage->fence, VK_TRUE, 100000000);
    }

    (*swapchain->jmethods->env)->CallVoidMethod(swapchain->jmethods->env, swapchain->jmethods->obj,
                                                swapchain->jmethods->updateWindowContent, swapchain->windowId);

    if (swapchain->presentMode == VK_PRESENT_MODE_FIFO_KHR) {
        SetIdleImageRequest* setIdleImageRequest = calloc(1, sizeof(SetIdleImageRequest));
        setIdleImageRequest->swapchain = swapchain;
        setIdleImageRequest->imageIndex = imageIndex;
        setIdleImageRequest->maxFramerate = context->maxFramerate;
        ThreadPool_run(context->threadPool, setIdleImageThread, setIdleImageRequest);
    }
    else swapchainImage->acquired = false;
}