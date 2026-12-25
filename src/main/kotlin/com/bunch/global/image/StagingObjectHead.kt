package com.bunch.global.image

/** Object metadata returned by HEAD on a staged upload before asynchronous processing. */
data class StagingObjectHead(
    val contentLength: Long,
    val contentType: String?
)
