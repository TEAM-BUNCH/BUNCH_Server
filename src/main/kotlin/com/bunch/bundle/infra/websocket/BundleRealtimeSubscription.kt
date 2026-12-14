package com.bunch.bundle.infra.websocket

data class BundleRealtimeSubscription(
    val id: String,
    val destination: String,
    val bunchId: Long? = null,
    val bundleId: Long? = null
)
