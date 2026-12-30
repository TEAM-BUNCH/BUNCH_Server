package com.bunch.push.infra

import java.time.Instant

data class PushResponse(
    val status: Int,
    val reason: String?,
    val retryAfter: Instant? = null
)
