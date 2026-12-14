package com.bunch.admin.application

import com.bunch.admin.infra.AdminLoginRateLimiter
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.admin.api.dto.AdminLoginResponse
import com.bunch.admin.api.dto.AdminProfileResponse
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminTokens
import org.springframework.dao.DataAccessException
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service

@Service
class AdminAuthService(
    private val accounts: AdminAccountRepository,
    private val sessions: AdminSessionRedisRepository,
    private val rateLimiter: AdminLoginRateLimiter
) {
    // Kept to this service: a PasswordEncoder bean would change what Spring Security sets up by itself.
    private val encoder = BCryptPasswordEncoder(HASH_STRENGTH)

    // A username that has no account is checked against this, so it takes as long as a wrong password does.
    private val noAccountHash = encoder.encode(AdminTokens.generate())

    /**
     * Logs an administrator in (admin specification 9.1.3). A username that is not there and a password that is wrong
     * give the same answer.
     */
    fun login(
        username: String,
        password: String,
        address: String
    ): AdminLoginResult {
        val name = username.trim()
        redisCall { rateLimiter.consume(name, address) }

        val account = accounts.findByUsername(name)
        // BCrypt reads 72 bytes only, and the encoder refuses more.
        val readable = password.toByteArray().size <= MAX_PASSWORD_BYTES
        val matches = readable && encoder.matches(password, account?.passwordHash ?: noAccountHash)
        if (account == null || !matches) throw BusinessException(ErrorCode.ADMIN_LOGIN_FAILED)

        val token = AdminTokens.generate()
        redisCall {
            sessions.create(AdminTokens.hash(token), account.id)
            rateLimiter.reset(name, address)
        }
        return AdminLoginResult(token, AdminLoginResponse(account.username, profileImageUrl = null))
    }

    fun logout(tokenHash: String) = redisCall {
        sessions.delete(tokenHash)
    }

    /** The account of the session, for the profile of the side bar. */
    fun profile(adminId: Long): AdminProfileResponse {
        val account = accounts.findById(adminId).orElseThrow { BusinessException(ErrorCode.UNAUTHORIZED) }
        return AdminProfileResponse(account.username, profileImageUrl = null)
    }

    // A session store that cannot be reached is told as such, not as an error of the server. Only the calls to it are
    // wrapped: a database that fails must not be told as the session store.
    private fun <T> redisCall(call: () -> T): T =
        try {
            call()
        } catch (ex: DataAccessException) {
            throw BusinessException(ErrorCode.AUTH_SESSION_UNAVAILABLE)
        }

    private companion object {
        const val HASH_STRENGTH = 12
        const val MAX_PASSWORD_BYTES = 72
    }
}
