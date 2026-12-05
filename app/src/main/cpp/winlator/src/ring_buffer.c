#include <unistd.h>
#include <stdio.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include <pthread.h>
#include <sys/mman.h>

#include "ring_buffer.h"
#include "time_utils.h"
#include "events.h"

#define STRUCT_OFFSETS() \
    struct Offsets { \
        uint32_t head; \
        uint32_t tail; \
        uint32_t status; \
        uint32_t readSemaphore; \
        uint32_t writeSemaphore; \
        void* buffer; \
    }

#define SEMAPHORE_WAIT_TIMEOUT_NS 16000000

#ifdef __ANDROID__
#include <android/log.h>
#define debug_printf(...) __android_log_print(ANDROID_LOG_DEBUG, "System.out", __VA_ARGS__)
#else
#define debug_printf(...) fprintf(stderr, __VA_ARGS__)
#endif

void RingBuffer_setHead(RingBuffer* ring, uint32_t head) {
    atomic_store_explicit(ring->head, head, memory_order_release);
}

uint32_t RingBuffer_getHead(RingBuffer* ring) {
    return atomic_load_explicit(ring->head, memory_order_acquire);
}

void RingBuffer_setTail(RingBuffer* ring, uint32_t tail) {
    return atomic_store_explicit(ring->tail, tail, memory_order_release);
}

uint32_t RingBuffer_getTail(RingBuffer* ring) {
    return atomic_load_explicit(ring->tail, memory_order_acquire);
}

void RingBuffer_setStatus(RingBuffer* ring, uint32_t status) {
    atomic_fetch_or_explicit(ring->status, status, memory_order_seq_cst);
}

void RingBuffer_unsetStatus(RingBuffer* ring, uint32_t status) {
    atomic_fetch_and_explicit(ring->status, ~status, memory_order_seq_cst);
}

bool RingBuffer_hasStatus(RingBuffer* ring, uint32_t status) {
    return (atomic_load_explicit(ring->status, memory_order_seq_cst) & status);
}

RingBuffer* RingBuffer_create(int shmFd, uint32_t bufferSize) {
    STRUCT_OFFSETS();

    int shmSize = RingBuffer_getSHMemSize(bufferSize);
    void* sharedData = mmap(NULL, shmSize, PROT_READ | PROT_WRITE, MAP_SHARED, shmFd, 0);
    if (sharedData == MAP_FAILED) return NULL;
    memset(sharedData, 0, shmSize);

    RingBuffer* ring = calloc(1, sizeof(RingBuffer));
    ring->useSemaphores = false;
    ring->sharedData = sharedData;
    ring->head = sharedData + offsetof(struct Offsets, head);
    ring->tail = sharedData + offsetof(struct Offsets, tail);
    ring->status = sharedData + offsetof(struct Offsets, status);
    ring->writeSemaphore = sharedData + offsetof(struct Offsets, writeSemaphore);
    ring->readSemaphore = sharedData + offsetof(struct Offsets, readSemaphore);
    ring->buffer = sharedData + offsetof(struct Offsets, buffer);
    ring->bufferSize = bufferSize;

    atomic_init(ring->writeSemaphore, bufferSize);
    atomic_init(ring->readSemaphore, 0);

    RingBuffer_setStatus(ring, RING_STATUS_IDLE);
    return ring;
}

RingBuffer* RingBuffer_createLegacyLayout(int shmFd, uint32_t bufferSize) {
    /* gladio 的 guest 端（libGL.so，来自独立的 gladio 仓库）用的还是加信号量之前的共享头
       布局：head/tail/status 之后直接就是 buffer（aarch64 上 offset 16）。本仓库为 vortek
       加了 readSemaphore/writeSemaphore 后 buffer 落到 24，而 gladio 侧没有跟着改。
       若 gladio 也按新布局映射，服务端读到的命令流会整体偏移 8 字节：解析出的请求码全是垃圾，
       表现为所有 OpenGL 程序黑屏、查询 GPU 信息之类的小工具一加载 libGL 就闪退。 */
    struct OffsetsLegacy {
        uint32_t head;
        uint32_t tail;
        uint32_t status;
        void* buffer;
    };

    int shmSize = RingBuffer_getSHMemSize(bufferSize);
    void* sharedData = mmap(NULL, shmSize, PROT_READ | PROT_WRITE, MAP_SHARED, shmFd, 0);
    if (sharedData == MAP_FAILED) return NULL;
    memset(sharedData, 0, shmSize);

    RingBuffer* ring = calloc(1, sizeof(RingBuffer));
    ring->useSemaphores = false;
    ring->sharedData = sharedData;
    ring->head = sharedData + offsetof(struct OffsetsLegacy, head);
    ring->tail = sharedData + offsetof(struct OffsetsLegacy, tail);
    ring->status = sharedData + offsetof(struct OffsetsLegacy, status);
    ring->buffer = sharedData + offsetof(struct OffsetsLegacy, buffer);
    ring->bufferSize = bufferSize;
    // 信号量在这个布局里不存在，也从未启用；置空，任何误用都会立刻崩而不是静默写坏数据区
    ring->readSemaphore = NULL;
    ring->writeSemaphore = NULL;

    RingBuffer_setStatus(ring, RING_STATUS_IDLE);
    return ring;
}

uint32_t RingBuffer_size(RingBuffer* ring) {
    return RingBuffer_getTail(ring) - RingBuffer_getHead(ring);
}

uint32_t RingBuffer_freeSpace(RingBuffer* ring) {
    return ring->bufferSize - RingBuffer_size(ring);
}

bool RingBuffer_read(RingBuffer* ring, void* data, uint32_t size) {
    if (size > ring->bufferSize) {
        debug_printf("ring: buffer overflow on read (%d/%d)\n", size, ring->bufferSize);
        return false;
    }

    if (!RingBuffer_waitForRead(ring, size)) return false;
    uint32_t head = RingBuffer_getHead(ring);
    uint32_t offset = head & (ring->bufferSize - 1);

    if ((offset + size) <= ring->bufferSize) {
        memcpy(data, ring->buffer + offset, size);
    }
    else {
        uint32_t start = ring->bufferSize - offset;
        memcpy(data, ring->buffer + offset, start);
        memcpy(data + start, ring->buffer, size - start);
    }

    RingBuffer_setHead(ring, head + size);
    if (ring->useSemaphores) writeSemaphore(ring->writeSemaphore, size);
    return true;
}

bool RingBuffer_write(RingBuffer* ring, const void* data, uint32_t size) {
    if (size > ring->bufferSize) {
        debug_printf("ring: buffer overflow on write (%d/%d)\n", size, ring->bufferSize);
        return false;
    }

    if (!RingBuffer_waitForWrite(ring, size)) return false;
    uint32_t tail = RingBuffer_getTail(ring);
    uint32_t offset = tail & (ring->bufferSize - 1);

    if ((offset + size) <= ring->bufferSize) {
        memcpy(ring->buffer + offset, data, size);
    }
    else {
        uint32_t start = ring->bufferSize - offset;
        memcpy(ring->buffer + offset, data, start);
        memcpy(ring->buffer, data + start, size - start);
    }

    RingBuffer_setTail(ring, tail + size);
    if (ring->useSemaphores) writeSemaphore(ring->readSemaphore, size);
    return true;
}

uint32_t RingBuffer_getSHMemSize(uint32_t bufferSize) {
    STRUCT_OFFSETS();

    return bufferSize + offsetof(struct Offsets, buffer);
}

void RingBuffer_free(RingBuffer* ring) {
    if (!ring) return;

    if (ring->sharedData) {
        RingBuffer_setStatus(ring, RING_STATUS_EXIT);
        munmap(ring->sharedData, RingBuffer_getSHMemSize(ring->bufferSize));
        ring->sharedData = NULL;
    }

    free(ring);
}

bool RingBuffer_waitForRead(RingBuffer* ring, uint32_t size) {
    if (ring->useSemaphores) {
        while (1) {
            if (waitSemaphore(ring->readSemaphore, size, SEMAPHORE_WAIT_TIMEOUT_NS)) break;
            if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
        }
    }
    else {
        uint32_t busyWaitIter = 0;
        do {
            if (RingBuffer_size(ring) >= size) break;
            busyWaitIter = busyWait(busyWaitIter);
            if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
        }
        while (1);
    }
    return true;
}

bool RingBuffer_waitForWrite(RingBuffer* ring, uint32_t size) {
    if (ring->useSemaphores) {
        while (1) {
            if (waitSemaphore(ring->writeSemaphore, size, SEMAPHORE_WAIT_TIMEOUT_NS)) break;
            if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
        }
    }
    else {
        uint32_t busyWaitIter = 0;
        do {
            if (RingBuffer_freeSpace(ring) >= size) break;
            busyWaitIter = busyWait(busyWaitIter);
            if (RingBuffer_hasStatus(ring, RING_STATUS_EXIT)) return false;
        }
        while (1);
    }
    return true;
}