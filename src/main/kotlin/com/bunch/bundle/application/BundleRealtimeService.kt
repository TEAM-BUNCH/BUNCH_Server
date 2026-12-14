package com.bunch.bundle.application

import com.bunch.bundle.infra.websocket.BundleRealtimeDestinations
import com.bunch.bundle.infra.websocket.BundleRealtimeSessionRegistry
import org.springframework.stereotype.Service

@Service
class BundleRealtimeService(
    private val registry: BundleRealtimeSessionRegistry
) {
    fun commandScope(destination: String?): Pair<Long, Long>? =
        BundleRealtimeDestinations.parseCommand(destination)?.let { it.bunchId to it.bundleId }

    fun disconnectBunch(bunchId: Long) {
        registry.removeForBunch(bunchId)
    }
}
