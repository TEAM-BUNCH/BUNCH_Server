package com.bunch.photo.application

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.ProcessingStatus

internal object PhotoSelectionSupport {
    const val DEFAULT_SIZE = 60
    const val MAX_SIZE = 100
    const val MAX_PHOTOS_PER_REQUEST = 50

    fun normalizeIds(photoIds: Collection<Long>, allowEmpty: Boolean): List<Long> {
        val ids = photoIds.toList()
        if (!allowEmpty && ids.isEmpty()) throw BusinessException(ErrorCode.INVALID_INPUT)
        if (ids.any { it <= 0L } || ids.distinct().size != ids.size) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        return ids
    }

    fun validateReadySelection(
        bunchId: Long,
        requestedIds: List<Long>,
        found: List<Photo>
    ): List<Photo> {
        if (found.size != requestedIds.size) throw BusinessException(ErrorCode.INVALID_INPUT)
        if (found.any { it.bunch.id != bunchId || it.processingStatus != ProcessingStatus.READY }) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }

        val byId = found.associateBy(Photo::id)
        if (requestedIds.any { it !in byId }) throw BusinessException(ErrorCode.INVALID_INPUT)
        return requestedIds.map { byId.getValue(it) }
    }
}
