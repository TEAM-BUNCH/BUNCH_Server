package com.bunch.auth.application

import com.bunch.auth.api.dto.AuthResponses
import com.bunch.global.oidc.SocialTokenVerifier
import com.bunch.global.redis.IdTokenReplayRepository
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenPair
import com.bunch.global.security.TokenProvider
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.oidc.AuthProvider
import com.bunch.member.domain.MemberRepository
import com.bunch.member.application.MemberSuspensionGuard
import com.bunch.member.application.SocialMemberRegistry
import com.bunch.push.application.PushDeviceService
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class AuthService(
    private val tokenProvider: TokenProvider,
    private val refreshTokens: RefreshTokenRepository,
    private val replayTokens: IdTokenReplayRepository,
    private val registry: SocialMemberRegistry,
    private val members: MemberRepository,
    verifiers: List<SocialTokenVerifier>,
    private val pushDevices: PushDeviceService,
    private val suspensions: MemberSuspensionGuard
) {
    private val verifiers = verifiers.associateBy { it.provider }

    fun login(
        provider: AuthProvider,
        idToken: String,
        nonce: String? = null
    ): TokenPair {
        val identity = (
            verifiers[provider]
                ?: throw BusinessException(ErrorCode.AUTH_PROVIDER_UNAVAILABLE)
        ).verify(idToken, nonce)

        if (!replayTokens.reserve(provider, idToken, identity.acceptedUntil)) {
            throw BusinessException(ErrorCode.TOKEN_REPLAY)
        }

        val member = registry.findOrCreate(provider, identity.subject)
        member.requireActive()

        val sessionId = UUID.randomUUID().toString()
        val pair = tokenProvider.generateToken(member.id, member.role.name, sessionId)
        refreshTokens.save(
            sessionId,
            member.id,
            pair.refreshToken,
            tokenProvider.getRefreshTokenValiditySeconds()
        )

        return pair
    }

    fun issueWsToken(userId: Long, sid: String): AuthResponses.WsTokenResponse {
        val active = try {
            refreshTokens.isActive(sid, userId)
        } catch (_: DataAccessException) {
            throw BusinessException(ErrorCode.AUTH_SESSION_UNAVAILABLE)
        }
        if (!active) throw BusinessException(ErrorCode.UNAUTHORIZED)
        members.findById(userId).orElse(null)?.requireActive()
            ?: throw BusinessException(ErrorCode.UNAUTHORIZED)
        suspensions.requireNotSuspended(userId)

        val token = tokenProvider.createWsToken(userId, sid)
        return AuthResponses.WsTokenResponse(token, tokenProvider.parseClaims(token).expiration.toInstant())
    }

    fun reissue(refreshToken: String): TokenPair {
        val (userId, sessionId) = try {
            if (
                !tokenProvider.validateToken(refreshToken) ||
                !tokenProvider.isRefreshToken(refreshToken)
            ) {
                throw BusinessException(ErrorCode.UNAUTHORIZED)
            }
            tokenProvider.getUserId(refreshToken) to
                tokenProvider.getSessionId(refreshToken)
        } catch (_: RuntimeException) {
            throw BusinessException(ErrorCode.UNAUTHORIZED)
        }
        if (!refreshTokens.isActive(sessionId, userId))
            throw BusinessException(ErrorCode.UNAUTHORIZED)

        val member = members.findById(userId).orElse(null)
        if (member == null) {
            refreshTokens.delete(sessionId, userId)
            throw BusinessException(ErrorCode.UNAUTHORIZED)
        }
        try {
            member.requireActive()
        } catch (exception: BusinessException) {
            refreshTokens.delete(sessionId, userId)
            throw exception
        }
        // Suspended members keep and rotate their normal session for suspension inquiry, logout, and withdrawal.
        // JwtAuthenticationFilter refuses all other routes with 403 USER_008.
        val pair = tokenProvider.generateToken(member.id, member.role.name, sessionId)
        if (
            !refreshTokens.compareAndRotate(
                sessionId,
                userId,
                refreshToken,
                pair.refreshToken,
                tokenProvider.getRefreshTokenValiditySeconds()
            )
        ) {
            throw BusinessException(ErrorCode.UNAUTHORIZED)
        }
        return pair
    }

    @Transactional
    fun logout(userId: String, sessionId: String) {
        val id = userId.toLongOrNull() ?: throw BusinessException(ErrorCode.UNAUTHORIZED)
        val sid = runCatching { UUID.fromString(sessionId) }.getOrNull()
            ?: throw BusinessException(ErrorCode.UNAUTHORIZED)
        members.findLockedById(id)?.requireActive() ?: throw BusinessException(ErrorCode.UNAUTHORIZED)
        if (!refreshTokens.isActive(sessionId, id)) throw BusinessException(ErrorCode.UNAUTHORIZED)
        pushDevices.logoutSession(id, sid)
        if (!refreshTokens.delete(sessionId, id))
            throw BusinessException(ErrorCode.UNAUTHORIZED)
    }
}
