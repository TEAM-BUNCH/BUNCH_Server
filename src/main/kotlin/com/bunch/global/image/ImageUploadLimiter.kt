package com.bunch.global.image

/** Reserve the maximum for spot and profile uploads where the body has not yet been validated. */
object ImageUploadLimiter {
    private val budget = ImageBudget(PhotoImageStorage.MAX_BYTES.toLong())

    fun <T> withPermit(action: () -> T): T = budget.withPermit(action = action)

    fun <T> withPermit(bytes: Int, action: () -> T): T =
        budget.withPermit(bytes.toLong(), action)
}
