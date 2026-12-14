package com.bunch.photo.application

fun interface PhotoFinalDeletionCallback {
    fun beforePhotoDelete(photoId: Long)

    companion object {
        val NONE = PhotoFinalDeletionCallback { }
    }
}
