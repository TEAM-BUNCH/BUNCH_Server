package com.bunch.global.image

import java.time.Instant

/** Signed R2 PUT target and the exact headers the client must send unchanged. */
data class PresignedPut(
    val url: String,
    val headers: Map<String, String>,
    val expiresAt: Instant
)
