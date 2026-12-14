package com.bunch.photo.api.dto

import java.time.LocalDate

data class PhotoDetailResponse(
    val photoId: Long,
    val imageUrl: String,
    val capturedDate: LocalDate?,
    val uploaders: List<PhotoDetailUploader>,
    val usedInDraftBundle: Boolean,
    val width: Int? = null,
    val height: Int? = null
)

data class PhotoDetailUploader(
    val memberId: Long,
    val nickname: String?,
    val imageUrl: String?
)
