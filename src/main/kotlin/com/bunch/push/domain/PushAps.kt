package com.bunch.push.domain

data class PushAps(
    val alert: PushAlert,
    val sound: String = "default"
)
