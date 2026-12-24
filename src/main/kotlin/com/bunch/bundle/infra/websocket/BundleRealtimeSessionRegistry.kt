package com.bunch.bundle.infra.websocket

import com.bunch.bundle.api.dto.BundleActor
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

@Component
class BundleRealtimeSessionRegistry {
    private val identities = ConcurrentHashMap<String, BundleActor>()
    private val subscriptions = ConcurrentHashMap<String, ConcurrentHashMap<String, BundleRealtimeSubscription>>()

    fun bind(connectionId: String, identity: BundleActor): Boolean {
        if (identities.putIfAbsent(connectionId, identity) != null) return false
        subscriptions[connectionId] = ConcurrentHashMap()
        return true
    }

    fun identity(connectionId: String?): BundleActor? =
        connectionId?.let(identities::get)

    fun addSubscription(
        connectionId: String,
        subscription: BundleRealtimeSubscription
    ): Boolean {
        val current = subscriptions[connectionId] ?: return false
        return current.putIfAbsent(subscription.id, subscription) == null
    }

    fun removeSubscription(connectionId: String, subscriptionId: String): Boolean =
        subscriptions[connectionId]?.remove(subscriptionId) != null

    fun hasSubscription(connectionId: String, destination: String): Boolean =
        subscriptions[connectionId]?.values?.any { it.destination == destination } == true

    fun hasSubscription(connectionId: String, id: String?, destination: String): Boolean =
        id != null && subscriptions[connectionId]?.get(id)?.destination == destination

    fun topicSubscription(
        connectionId: String,
        destination: String
    ): BundleRealtimeSubscription? =
        subscriptions[connectionId]?.values?.firstOrNull {
            it.destination == destination && it.bundleId != null
        }

    fun revokeBunch(memberId: Long, bunchId: Long) {
        identities.forEach { (connectionId, actor) ->
            if (actor.memberId == memberId) {
                subscriptions[connectionId]?.values?.removeIf { it.bunchId == bunchId && it.bundleId == null }
            }
        }
    }

    fun remove(connectionId: String) {
        identities.remove(connectionId)
        subscriptions.remove(connectionId)
    }

    /** Removes connections that currently subscribe to the deleted bunch or one of its bundles. */
    fun removeForBunch(bunchId: Long) {
        subscriptions.entries
            .filter { (_, current) -> current.values.any { it.bunchId == bunchId } }
            .map { it.key }
            .forEach(::remove)
    }
}
