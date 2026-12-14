package com.bunch.photo.api.dto

import com.bunch.photo.domain.PhotoUploadKind

data class PhotoUploadResponse(
    val photoId: Long,
    val result: PhotoUploadKind
)
