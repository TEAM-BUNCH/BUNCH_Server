package com.bunch.global

import com.bunch.global.common.JsonCursorCodec
import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.security.JwtSessionDetails
import com.bunch.global.security.requireSessionId
import com.bunch.global.security.sessionIdOrNull
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import java.security.MessageDigest

class SharedUtilitiesTest {
    private data class DummyCursor(val id: Long, val label: String)

    @Test
    fun `sha256 helpers preserve exact byte formats`() {
        val raw = Sha256.hex("hello")
        val expectedRaw = MessageDigest.getInstance("SHA-256")
            .digest("hello".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertThat(raw).isEqualTo(expectedRaw)

        val prefixed = Sha256.lengthPrefixed(12L, "abc")
        assertThat(prefixed).isEqualTo(Sha256.hex("2:123:abc"))

        val joined = Sha256.joined("|", listOf(1L, null, "x"))
        assertThat(joined).isEqualTo(Sha256.hex("1|null|x"))
    }

    @Test
    fun `json cursor codec round-trips and maps invalid inputs`() {
        val codec = JsonCursorCodec(jacksonObjectMapper().findAndRegisterModules())
        val encoded = codec.encode(DummyCursor(42L, "cursor"))

        val decoded = codec.decode(encoded, 256, DummyCursor::class.java)
        assertThat(decoded).isEqualTo(DummyCursor(42L, "cursor"))

        assertThatThrownBy { codec.decode("   ", 256, DummyCursor::class.java) }
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT)

        assertThatThrownBy { codec.decode("x".repeat(11), 10, DummyCursor::class.java) }
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT)

        assertThatThrownBy { codec.decode("not-base64!!!", 256, DummyCursor::class.java) }
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode").isEqualTo(ErrorCode.INVALID_INPUT)
    }

    @Test
    fun `authentication session helpers extract session id safely`() {
        val authWithSession = UsernamePasswordAuthenticationToken("1", null, emptyList()).apply {
            details = JwtSessionDetails("session-123")
        }
        val authWithoutSession = UsernamePasswordAuthenticationToken("1", null, emptyList())

        assertThat(authWithSession.sessionIdOrNull()).isEqualTo("session-123")
        assertThat(authWithSession.requireSessionId()).isEqualTo("session-123")
        assertThat(authWithoutSession.sessionIdOrNull()).isNull()
        assertThatThrownBy { authWithoutSession.requireSessionId() }
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode").isEqualTo(ErrorCode.UNAUTHORIZED)
    }
}
