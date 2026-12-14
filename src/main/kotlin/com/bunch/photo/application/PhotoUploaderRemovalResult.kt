package com.bunch.photo.application

data class PhotoUploaderRemovalResult(
    val photoId: Long,
    val uploaderRemoved: Boolean,
    val photoDeleted: Boolean
)
