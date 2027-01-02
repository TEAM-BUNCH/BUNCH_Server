package com.bunch.global.image

/** Inspected photo dimensions share the process-wide pixel budget with full-size reservations. */
object ImageDecodeLimiter {
    private const val MAX_PIXELS = 4096L * 4096
    private val budget = ImageBudget(MAX_PIXELS)

    @JvmStatic
    fun <T> withPermit(action: () -> T): T = budget.withPermit(action = action)

    internal inline fun <T> withPermit(pixels: Long, action: () -> T): T =
        budget.withPermit(pixels, action)
}
