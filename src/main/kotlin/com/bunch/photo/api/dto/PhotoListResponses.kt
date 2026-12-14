package com.bunch.photo.api.dto

import java.time.LocalDate
import java.time.LocalTime

data class PhotoListResponse(
    val totalCount: Long,
    val photos: List<PhotoListItem>,
    val nextCursor: String?
)

data class PhotoListItem(
    val photoId: Long,
    val thumbnailUrl: String,
    val capturedDate: LocalDate,
    val capturedTime: LocalTime?,
    val uploaderIds: List<Long>,
    val usedInDraftBundle: Boolean,
    val width: Int? = null,
    val height: Int? = null
)
