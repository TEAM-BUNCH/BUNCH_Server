package com.bunch.photo.application

import com.bunch.photo.domain.PhotoUploadKind
data class PhotoUploadResult(val photoId: Long, val kind: PhotoUploadKind)
