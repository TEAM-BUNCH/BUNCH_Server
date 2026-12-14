package com.bunch.bundle.infra.websocket

import com.bunch.bundle.api.dto.BundleActor
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.sessionIdOrNull
import com.bunch.global.security.TokenProvider
import com.bunch.member.application.MemberSuspensionGuard
import org.springframework.http.HttpHeaders
import org.springframework.messaging.Message
import org.springframework.messaging.MessageChannel
import org.springframework.messaging.support.ChannelInterceptor
import org.springframework.messaging.support.MessageBuilder
import org.springframework.messaging.support.MessageHeaderAccessor
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component

@Component
class BundleRealtimeAuthInterceptor(
    private val tokenProvider: TokenProvider,
    private val sessions: RefreshTokenRepository,
    private val registry: BundleRealtimeSessionRegistry,
    private val suspensions: MemberSuspensionGuard
) : ChannelInterceptor {
    override fun preSend(message: Message<*>, channel: MessageChannel): Message<*>? {
        val accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor::class.java)
            ?: StompHeaderAccessor.wrap(message)
        val connectionId = accessor.sessionId ?: return null
        return when (accessor.command) {
            StompCommand.CONNECT -> authenticate(message, accessor, connectionId)
            StompCommand.DISCONNECT -> {
                registry.remove(connectionId)
                message
            }
            else -> authorizeExisting(message, accessor, connectionId)
        }
    }

    private fun authenticate(
        message: Message<*>,
        accessor: StompHeaderAccessor,
        connectionId: String
    ): Message<*>? {
        if (registry.identity(connectionId) != null) return null
        val header = accessor.getFirstNativeHeader(HttpHeaders.AUTHORIZATION) ?: return null
        val token = header.takeIf { it.startsWith("Bearer ") }
            ?.substringAfter("Bearer ")
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val authentication = try {
            tokenProvider.getConnectAuthentication(token)
        } catch (_: RuntimeException) {
            return null
        }
        val authSessionId = authentication.sessionIdOrNull() ?: return null
        val memberId = authentication.principal.toString().toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (!usable(authSessionId, memberId) || !registry.bind(connectionId, BundleActor(memberId, authSessionId))) {
            return null
        }
        accessor.user = authentication
        accessor.setLeaveMutable(true)
        return MessageBuilder.createMessage(message.payload, accessor.messageHeaders)
    }

    private fun authorizeExisting(
        message: Message<*>,
        accessor: StompHeaderAccessor,
        connectionId: String
    ): Message<*>? {
        // Credentials are accepted only on the native CONNECT frame. In particular, do not
        // let a later SEND replace the authenticated principal.
        if (accessor.getFirstNativeHeader(HttpHeaders.AUTHORIZATION) != null) return null
        val identity = registry.identity(connectionId) ?: return null
        val authentication = accessor.user as? Authentication ?: return null
        val memberId = authentication.principal.toString().toLongOrNull() ?: return null
        val authSessionId = authentication.sessionIdOrNull() ?: return null
        if (memberId != identity.memberId || authSessionId != identity.sessionId) return null
        if (!usable(identity.sessionId, identity.memberId)) {
            registry.remove(connectionId)
            return null
        }
        return message
    }

    // The session is still there and the member is not suspended (admin 9.3.19). Unknown counts as no.
    private fun usable(
        sessionId: String,
        memberId: Long
    ): Boolean = try {
        sessions.isActive(sessionId, memberId) && suspensions.active(memberId) == null
    } catch (_: RuntimeException) {
        false
    }
}
