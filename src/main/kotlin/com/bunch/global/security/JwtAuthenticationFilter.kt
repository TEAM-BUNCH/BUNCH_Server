package com.bunch.global.security

import com.bunch.global.common.ApiResponse
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.dao.DataAccessException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
class JwtAuthenticationFilter(
    private val tokenProvider: TokenProvider,
    private val sessions: RefreshTokenRepository,
    private val objectMapper: ObjectMapper,
    private val suspensions: MemberSuspensionCheck,
    private val owners: BunchOwnerCheck
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain
    ) {
        val bearer = request.getHeader("Authorization")
        val token = bearer
            ?.takeIf { it.startsWith("Bearer ") }
            ?.substring(7)
        if (token != null) {
            val authentication = try {
                when {
                    tokenProvider.validateToken(token) && tokenProvider.isAccessToken(token) ->
                        tokenProvider.getAuthentication(token)
                    tokenProvider.isWsToken(token) -> {
                        refuse(response, ErrorCode.UNAUTHORIZED)
                        return
                    }
                    else -> null
                }
            } catch (_: RuntimeException) {
                null
            }
            if (authentication == null) {
                SecurityContextHolder.clearContext()
            } else {
                val sessionId = (
                    authentication.details as JwtSessionDetails
                ).sessionId
                val memberId = authentication.principal.toString().toLong()
                val active: Boolean
                val suspension: Any?
                try {
                    active = sessions.isActive(sessionId, memberId)
                    suspension = if (active && !passesSuspension(request)) {
                        suspensions.active(memberId)?.takeUnless { permitsHandover(request, memberId) }
                    } else {
                        null
                    }
                } catch (_: DataAccessException) {
                    refuse(response, ErrorCode.AUTH_SESSION_UNAVAILABLE)
                    return
                }
                // The session stays: the member can use the app again when the suspension is over.
                if (suspension != null) {
                    refuse(response, ErrorCode.MEMBER_SUSPENDED, suspension)
                    return
                }
                if (active) {
                    SecurityContextHolder.getContext().authentication = authentication
                    if (MDC.get("traceId") != null) {
                        MDC.put("userId", authentication.principal.toString())
                    }
                } else {
                    SecurityContextHolder.clearContext()
                }
            }
        }
        filterChain.doFilter(request, response)
    }

    private fun permitsHandover(request: HttpServletRequest, memberId: Long): Boolean {
        val route = when (request.method) {
            "GET" -> MEMBERSHIPS
            "POST" -> OWNER_TRANSFER
            else -> return false
        }
        val bunchId = route.matchEntire(request.requestURI)?.groupValues?.get(1)?.toLongOrNull()
            ?: return false
        return owners.isActiveOwner(memberId, bunchId)
    }

    // An already-authenticated suspended member may read their suspension, log out, or withdraw.
    // Login and reissue return normal sessions and are checked by AuthService.
    private fun passesSuspension(request: HttpServletRequest): Boolean {
        val method = request.method
        val path = request.requestURI
        return when (method) {
            "GET" -> path == SUSPENSION_PATH || path == WITHDRAWAL_CHECK_PATH
            "POST" -> path == LOGOUT_PATH ||
                path == REISSUE_PATH ||
                path in LOGIN_PATHS ||
                path == WITHDRAWAL_PATH
            else -> false
        }
    }

    private fun refuse(
        response: HttpServletResponse,
        error: ErrorCode,
        detail: Any? = null
    ) {
        SecurityContextHolder.clearContext()
        response.status = error.status
        response.contentType = "application/json;charset=UTF-8"
        objectMapper.writeValue(response.writer, ApiResponse.fail(error.code, error.messageKey, detail))
    }

    private companion object {
        val MEMBERSHIPS = Regex("/api/v1/bunches/([1-9][0-9]{0,18})/memberships")
        val OWNER_TRANSFER = Regex("/api/v1/bunches/([1-9][0-9]{0,18})/owner-transfer")
        const val AUTH_PATH = "/api/v1/auth/"
        const val LOGOUT_PATH = "${AUTH_PATH}logout"
        const val REISSUE_PATH = "${AUTH_PATH}reissue"
        val LOGIN_PATHS = setOf(
            "${AUTH_PATH}apple/login",
            "${AUTH_PATH}google/login",
            "${AUTH_PATH}kakao/login"
        )
        const val SUSPENSION_PATH = "/api/v1/members/me/suspension"
        const val WITHDRAWAL_PATH = "/api/v1/members/me/withdrawal"
        const val WITHDRAWAL_CHECK_PATH = "$WITHDRAWAL_PATH/check"
    }
}
