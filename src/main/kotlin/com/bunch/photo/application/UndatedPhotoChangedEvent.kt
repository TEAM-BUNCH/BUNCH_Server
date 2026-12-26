package com.bunch.photo.application

/** Undated removals affect the photo box but have no recommendation date to recalculate. */
data class UndatedPhotoChangedEvent(val bunchId: Long)
