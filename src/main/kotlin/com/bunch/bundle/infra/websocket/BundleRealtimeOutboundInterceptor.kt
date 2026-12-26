package com.bunch.bundle.infra.websocket

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.member.application.MemberSuspensionGuard
import com.bunch.bundle.application.BundleAccessService
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.api.dto.BundleActor
import com.bunch.global.redis.RefreshTokenRepository
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.messaging.Message
import org.springframework.messaging.MessageChannel
import org.springframework.messaging.support.ChannelInterceptor
import org.springframework.messaging.simp.SimpMessageType
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.stereotype.Component
import java.nio.ByteBuffer

@Component
class BundleRealtimeOutboundInterceptor(
    private val sessions: RefreshTokenRepository,
    private val access: BundleAccessService,
    private val registry: BundleRealtimeSessionRegistry,
    private val mapper: ObjectMapper,
    private val memberSuspensions: MemberSuspensionGuard,
    private val bunchSuspensions: BunchSuspensionGuard
) : ChannelInterceptor {
    override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? {
        val accessor = StompHeaderAccessor.wrap(message)
        // Broker deliveries are SimpMessageType.MESSAGE even when the STOMP command has
        // not been restored by the protocol handler. Authorize those deliveries by the
        // semantic message type so a null command cannot bypass this interceptor.
        if (accessor.messageType != SimpMessageType.MESSAGE) return message

        val connectionId = accessor.sessionId ?: return null
        val identity = registry.identity(connectionId) ?: return null
        if (!isActive(connectionId, identity)) return null

        val destination = accessor.destination ?: return null
        val payload = payloadTree(message.payload) ?: return null
        val bunchTopic = BundleRealtimeDestinations.parseBunchTopic(destination)
        val notificationDestination = "${BundleRealtimeDestinations.NOTIFICATIONS}-user$connectionId"
        return when {
            bunchTopic != null && registry.hasSubscription(connectionId, accessor.subscriptionId, destination) ->
                message.takeIf {
                    payload["type"]?.asText() in BUNCH_TYPES &&
                        payload.longField("bunchId") == bunchTopic &&
                        readableChange(identity.memberId, bunchTopic, payload)
                }

            destination == notificationDestination &&
                registry.hasSubscription(connectionId, BundleRealtimeDestinations.NOTIFICATION_QUEUE) ->
                message.takeIf {
                    payload["type"]?.asText() in NOTIFICATION_TYPES &&
                        readableChange(identity.memberId, payload.longField("bunchId") ?: return null, payload)
                }

            privateDelivery(connectionId, destination) ->
                message.takeIf { privatePayloadIsReadable(identity.memberId, payload) }

            BundleRealtimeDestinations.parseTopic(destination) != null ->
                topicDelivery(connectionId, destination, identity.memberId, payload, message)

            else -> null
        }
    }

    private fun readableChange(memberId: Long, bunchId: Long, payload: JsonNode): Boolean = runCatching {
        if (payload.size() != 2) return false
        memberSuspensions.requireNotSuspended(memberId)
        bunchSuspensions.requireNotSuspended(bunchId)
        access.requireMember(memberId, bunchId)
        true
    }.getOrDefault(false)

    private companion object {
        val NOTIFICATION_TYPES = setOf("NOTIFICATION_CREATED", "NOTIFICATION_CHANGED")
        val BUNCH_TYPES = setOf(
            "BUNDLE_PUBLISHED", "MEMBER_JOINED", "MEMBER_LEFT", "PHOTO_CHANGED", "BUNCH_HOME_CHANGED"
        )
    }

    private fun topicDelivery(
        connectionId: String,
        destination: String,
        memberId: Long,
        payload: JsonNode,
        message: Message<*>
    ): Message<*>? {
        val subscription = registry.topicSubscription(connectionId, destination) ?: return null
        val bunchId = payload.longField("bunchId") ?: return null
        val bundleId = payload.longField("bundleId") ?: return null
        if (subscription.bunchId != bunchId || subscription.bundleId != bundleId) return null

        val eventType = payload["type"]?.takeIf { it.isTextual }?.asText()
        if (eventType == BundleEventType.DELETED.name) {
            return runCatching {
                access.requireMember(memberId, bunchId)
                message
            }.getOrNull()
        }
        return runCatching {
            access.read(memberId, bunchId, bundleId)
            message
        }.getOrNull()
    }

    private fun privateDelivery(connectionId: String, destination: String): Boolean =
        registry.hasSubscription(connectionId, BundleRealtimeDestinations.ACTIVITY_QUEUE) &&
            BundleRealtimeDestinations.isPrivateDelivery(destination, BundleRealtimeDestinations.ACTIVITY_QUEUE)

    private fun privatePayloadIsReadable(memberId: Long, payload: JsonNode): Boolean {
        val bunchId = payload.longField("bunchId") ?: return false
        val bundleId = payload.longField("bundleId") ?: return false
        return runCatching {
            access.read(memberId, bunchId, bundleId)
            true
        }.getOrDefault(false)
    }

    private fun isActive(connectionId: String, identity: BundleActor): Boolean {
        val active = try {
            sessions.isActive(identity.sessionId, identity.memberId)
        } catch (_: RuntimeException) {
            false
        }
        if (!active) registry.remove(connectionId)
        return active
    }

    private fun payloadTree(payload: Any?): JsonNode? = runCatching {
        when (payload) {
            is ByteArray -> mapper.readTree(payload)
            is String -> mapper.readTree(payload)
            is ByteBuffer -> {
                val copy = payload.asReadOnlyBuffer()
                val bytes = ByteArray(copy.remaining())
                copy.get(bytes)
                mapper.readTree(bytes)
            }
            null -> null
            else -> mapper.valueToTree(payload)
        }
    }.getOrNull()

    private fun JsonNode.longField(name: String): Long? = this[name]
        ?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
        ?.asLong()
        ?.takeIf { it > 0 }
}
