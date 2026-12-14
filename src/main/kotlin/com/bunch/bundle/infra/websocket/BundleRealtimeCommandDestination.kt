package com.bunch.bundle.infra.websocket

data class BundleRealtimeCommandDestination(
    val bunchId: Long,
    val bundleId: Long,
    val command: BundleRealtimeCommand
)
