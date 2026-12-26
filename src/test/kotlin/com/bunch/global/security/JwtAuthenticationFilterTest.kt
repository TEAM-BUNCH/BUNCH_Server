package com.bunch.global.security

import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.member.application.MemberSuspensionGuard
import com.bunch.member.domain.MemberSuspensionNotice
import com.fasterxml.jackson.databind.SerializationFeature
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import io.jsonwebtoken.security.Keys
import java.time.Instant
import java.util.Date
import java.util.UUID
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.slf4j.MDC
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.util.Base64

class JwtAuthenticationFilterTest {
    private val tokens = TokenProvider(Base64.getEncoder().encodeToString(ByteArray(64) { 7 }))
    private val sessions = mock(RefreshTokenRepository::class.java)
    private val objectMapper = jacksonObjectMapper()
        .findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val owners = mock(BunchOwnerCheck::class.java)
    private val filter =
        JwtAuthenticationFilter(tokens, sessions, objectMapper, mock(MemberSuspensionGuard::class.java), owners)
    private val chain = mock(FilterChain::class.java)
    private val request = MockHttpServletRequest()
    private val response = MockHttpServletResponse()

    @AfterEach
    fun clearContext() {
        SecurityContextHolder.clearContext()
        MDC.clear()
    }

    @Test
    fun `WS bearer cannot reach even a public token issuing route`() {
        for (expired in listOf(false, true)) {
            val issuedAt = Date(System.currentTimeMillis() - if (expired) 120_000 else 10_000)
            val token = Jwts.builder().setSubject("7").claim("sid", UUID.randomUUID().toString())
                .claim("tokenType", "ws").setAudience("bunch-ws").setId(UUID.randomUUID().toString())
                .setIssuedAt(issuedAt).setExpiration(Date(issuedAt.time + 60_000))
                .signWith(Keys.hmacShaKeyFor(ByteArray(64) { 7 }), SignatureAlgorithm.HS512).compact()
            val wsRequest = MockHttpServletRequest("POST", "/api/v1/auth/google/login")
            wsRequest.addHeader("Authorization", "Bearer $token")
            val wsResponse = MockHttpServletResponse()

            filter.doFilter(wsRequest, wsResponse, chain)

            assertEquals(401, wsResponse.status)
            assertNull(SecurityContextHolder.getContext().authentication)
            assertEquals("AUTH_001", objectMapper.readTree(wsResponse.contentAsString).path("error").path("code").asText())
        }
        verifyNoInteractions(sessions, chain)
    }

    @Test
    fun `valid access token and live session authenticate before continuing chain`() {
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        request.addHeader("Authorization", "Bearer ${pair.accessToken}")
        `when`(sessions.isActive(sid, 7)).thenReturn(true)

        filter.doFilter(request, response, chain)

        val authentication = SecurityContextHolder.getContext().authentication
        assertEquals("7", authentication.principal)
        assertEquals(sid, (authentication.details as JwtSessionDetails).sessionId)
        verify(sessions).isActive(sid, 7)
        verify(chain).doFilter(request, response)
        assertEquals(200, response.status)
        assertNull(MDC.get("userId"))
    }

    @Test
    fun `authentication updates the request user before downstream logging`() {
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        request.addHeader("Authorization", "Bearer ${pair.accessToken}")
        `when`(sessions.isActive(sid, 7)).thenReturn(true)
        MDC.put("traceId", "request-scope")
        MDC.put("userId", "GUEST")
        doAnswer {
            assertEquals("7", MDC.get("userId"))
            null
        }.`when`(chain).doFilter(request, response)

        filter.doFilter(request, response, chain)

        verify(chain).doFilter(request, response)
    }

    @Test
    fun `absent session leaves request unauthenticated for security chain rejection`() {
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        request.addHeader("Authorization", "Bearer ${pair.accessToken}")
        `when`(sessions.isActive(sid, 7)).thenReturn(false)

        filter.doFilter(request, response, chain)

        assertNull(SecurityContextHolder.getContext().authentication)
        verify(sessions).isActive(sid, 7)
        verify(chain).doFilter(request, response)
        assertTrue(response.contentAsString.isEmpty())
    }

    @Test
    fun `malformed JWT remains unauthenticated without consulting Redis`() {
        request.addHeader("Authorization", "Bearer malformed")

        filter.doFilter(request, response, chain)

        assertNull(SecurityContextHolder.getContext().authentication)
        verifyNoInteractions(sessions)
        verify(chain).doFilter(request, response)
    }

    @Test
    fun `Redis outage returns service unavailable envelope and stops chain without leaking exception`() {
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        request.addHeader("Authorization", "Bearer ${pair.accessToken}")
        `when`(sessions.isActive(sid, 7)).thenThrow(DataAccessResourceFailureException("private connection details"))

        filter.doFilter(request, response, chain)

        assertEquals(503, response.status)
        assertEquals("application/json;charset=UTF-8", response.contentType)
        assertEquals(objectMapper.readTree("""{"success":false,"data":null,"error":{"code":"AUTH_018","message":"error.auth_session_unavailable","detail":null}}"""),
            objectMapper.readTree(response.contentAsString))
        assertNull(SecurityContextHolder.getContext().authentication)
        verify(sessions).isActive(sid, 7)
        verifyNoInteractions(chain)
    }

    @Test
    fun `suspended owner passes exact withdrawal and handover method-path pairs`() {
        val end = Instant.parse("2026-12-27T14:59:59Z")
        val notice = MemberSuspensionNotice("SPAM", end)
        val guard = mock(MemberSuspensionCheck::class.java)
        `when`(guard.active(7)).thenReturn(notice)
        val suspensionFilter = JwtAuthenticationFilter(tokens, sessions, objectMapper, guard, owners)
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        `when`(sessions.isActive(sid, 7)).thenReturn(true)

        `when`(owners.isActiveOwner(7, 1)).thenReturn(true)
        val allowed = listOf(
            "GET" to "/api/v1/bunches/1/memberships",
            "POST" to "/api/v1/bunches/1/owner-transfer",
            "POST" to "/api/v1/auth/logout",
            "GET" to "/api/v1/members/me/suspension",
            "GET" to "/api/v1/members/me/withdrawal/check",
            "POST" to "/api/v1/members/me/withdrawal"
        )
        allowed.forEach { (method, path) ->
            SecurityContextHolder.clearContext()
            val req = MockHttpServletRequest(method, path)
            req.addHeader("Authorization", "Bearer ${pair.accessToken}")
            val res = MockHttpServletResponse()
            val localChain = mock(FilterChain::class.java)

            suspensionFilter.doFilter(req, res, localChain)

            assertEquals(200, res.status, "$method $path should pass")
            assertEquals("7", SecurityContextHolder.getContext().authentication?.principal)
            verify(localChain).doFilter(req, res)
        }
    }

    @Test
    fun `owner lookup failure on handover stops the request without exposing the cause`() {
        val guard = mock(MemberSuspensionCheck::class.java)
        `when`(guard.active(7)).thenReturn(MemberSuspensionNotice("SPAM", null))
        `when`(owners.isActiveOwner(7, 1)).thenThrow(DataAccessResourceFailureException("db details"))
        val pair = tokens.generateToken(7, "ROLE_USER")
        `when`(sessions.isActive(tokens.getSessionId(pair.accessToken), 7)).thenReturn(true)
        val req = MockHttpServletRequest("POST", "/api/v1/bunches/1/owner-transfer")
        req.addHeader("Authorization", "Bearer ${pair.accessToken}")

        JwtAuthenticationFilter(tokens, sessions, objectMapper, guard, owners).doFilter(req, response, chain)

        assertEquals(503, response.status)
        assertEquals("AUTH_018", objectMapper.readTree(response.contentAsString).path("error").path("code").asText())
        assertFalse(response.contentAsString.contains("db details"))
        verifyNoInteractions(chain)
    }

    @Test
    fun `suspended member is refused on wrong HTTP methods and non-allowed routes with legacy detail`() {
        val end = Instant.parse("2026-12-27T14:59:59Z")
        val notice = MemberSuspensionNotice("SPAM", end)
        val guard = mock(MemberSuspensionCheck::class.java)
        `when`(guard.active(7)).thenReturn(notice)
        val suspensionFilter = JwtAuthenticationFilter(tokens, sessions, objectMapper, guard, owners)
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        `when`(sessions.isActive(sid, 7)).thenReturn(true)

        `when`(owners.isActiveOwner(7, 1)).thenReturn(true)
        val refused = listOf(
            "GET" to "/api/v1/auth/logout",
            "GET" to "/api/v1/auth/reissue",
            "POST" to "/api/v1/members/me/suspension",
            "DELETE" to "/api/v1/members/me/suspension",
            "POST" to "/api/v1/members/me/withdrawal/check",
            "GET" to "/api/v1/members/me/withdrawal",
            "DELETE" to "/api/v1/members/me/withdrawal",
            "GET" to "/api/v1/members/me/onboarding",
            "GET" to "/api/v1/members/me",
            "POST" to "/api/v1/auth/ws-token",
            "GET" to "/api/v1/auth/apple/login",
            "POST" to "/api/v1/auth/foo/login",
            "GET" to "/api/v1/bunches/2/memberships",
            "POST" to "/api/v1/bunches/2/owner-transfer",
            "POST" to "/api/v1/bunches/1/memberships",
            "GET" to "/api/v1/bunches/1/owner-transfer",
            "HEAD" to "/api/v1/bunches/1/memberships",
            "GET" to "/api/v1/bunches/01/memberships",
            "GET" to "/api/v1/bunches/1/memberships/",
            "POST" to "/api/v1/bunches/1/owner-transfer/extra",
            "POST" to "/api/v1/bunches/9223372036854775808/owner-transfer"
        )
        refused.forEach { (method, path) ->
            SecurityContextHolder.clearContext()
            val req = MockHttpServletRequest(method, path)
            req.addHeader("Authorization", "Bearer ${pair.accessToken}")
            val res = MockHttpServletResponse()
            val localChain = mock(FilterChain::class.java)

            suspensionFilter.doFilter(req, res, localChain)

            assertEquals(403, res.status, "$method $path should be refused")
            assertNull(SecurityContextHolder.getContext().authentication)
            val body = objectMapper.readTree(res.contentAsString)
            assertEquals("USER_008", body.path("error").path("code").asText())
            val detail = body.path("error").path("detail")
            assertEquals(setOf("reason", "endsAt"), detail.fieldNames().asSequence().toSet())
            assertEquals("SPAM", detail.path("reason").asText())
            assertEquals(end, Instant.parse(detail.path("endsAt").asText()))
            verifyNoInteractions(localChain)
        }
    }

    @Test
    fun `revoked session on suspension and withdrawal routes remains unauthenticated without consulting suspension check`() {
        val guard = mock(MemberSuspensionCheck::class.java)
        val suspensionFilter = JwtAuthenticationFilter(tokens, sessions, objectMapper, guard, owners)
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        `when`(sessions.isActive(sid, 7)).thenReturn(false)

        listOf(
            "GET" to "/api/v1/members/me/suspension",
            "GET" to "/api/v1/members/me/withdrawal/check",
            "POST" to "/api/v1/members/me/withdrawal"
        ).forEach { (method, path) ->
            SecurityContextHolder.clearContext()
            val req = MockHttpServletRequest(method, path)
            req.addHeader("Authorization", "Bearer ${pair.accessToken}")
            val res = MockHttpServletResponse()
            val localChain = mock(FilterChain::class.java)

            suspensionFilter.doFilter(req, res, localChain)

            assertNull(SecurityContextHolder.getContext().authentication)
            verify(localChain).doFilter(req, res)
        }
        verify(sessions, times(3)).isActive(sid, 7)
        verifyNoInteractions(guard)
    }

    @Test
    fun `suspension lookup failure returns AUTH_018 and stops filter chain`() {
        val guard = mock(MemberSuspensionCheck::class.java)
        val suspensionFilter = JwtAuthenticationFilter(tokens, sessions, objectMapper, guard, owners)
        val pair = tokens.generateToken(7, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        `when`(sessions.isActive(sid, 7)).thenReturn(true)
        `when`(guard.active(7)).thenThrow(DataAccessResourceFailureException("db details"))
        val req = MockHttpServletRequest("GET", "/api/v1/members/me/onboarding")
        req.addHeader("Authorization", "Bearer ${pair.accessToken}")

        suspensionFilter.doFilter(req, response, chain)

        assertEquals(503, response.status)
        assertEquals(
            "AUTH_018",
            objectMapper.readTree(response.contentAsString).path("error").path("code").asText()
        )
        assertNull(SecurityContextHolder.getContext().authentication)
        verifyNoInteractions(chain)
    }
}
