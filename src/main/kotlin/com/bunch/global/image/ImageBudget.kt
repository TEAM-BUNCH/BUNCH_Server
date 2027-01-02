package com.bunch.global.image

import java.util.concurrent.Semaphore

/** One or two maximum-sized inputs, divided into quarters. Acquire the entire reservation atomically. */
internal class ImageBudget(
    private val maximum: Long,
    heapBytes: Long = Runtime.getRuntime().maxMemory()
) {
    // A maximum-sized raster may need a second RGB copy plus native encoder buffers.
    private val permits = Semaphore(if (heapBytes < 768L * 1024 * 1024) 4 else 8, true)

    internal inline fun <T> withPermit(size: Long = maximum, action: () -> T): T {
        require(size in 1..maximum)
        val units = ((size * 4 - 1) / maximum + 1).toInt()
        try {
            permits.acquire(units)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Image processing interrupted", interrupted)
        }
        return try {
            action()
        } finally {
            permits.release(units)
        }
    }
}
