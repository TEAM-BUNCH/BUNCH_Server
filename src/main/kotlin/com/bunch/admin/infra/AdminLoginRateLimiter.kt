package com.bunch.admin.infra

import com.bunch.global.redis.RedisFixedWindowRateLimiter
import com.bunch.global.security.AdminTokens
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Limits the tries to log in to BUNCH Admin (admin specification 9.1.3 logic 3). A try is counted before the password
 * is looked at, so tries that run at the same time cannot get past the limit. The tries are counted for one address
 * whatever the username, for the username from one address, and for the username from anywhere, in case the address
 * cannot be told apart.
 */
@Component
class AdminLoginRateLimiter(
    private val limiter: RedisFixedWindowRateLimiter,
    @Value("\${admin.login.attempts-per-ip:30}")
    private val ipLimit: Int,
    @Value("\${admin.login.attempts-per-address:5}")
    private val addressLimit: Int,
    @Value("\${admin.login.attempts-per-username:20}")
    private val usernameLimit: Int,
    @Value("\${admin.login.window:PT10M}")
    private val window: Duration
) {
    init {
        require(ipLimit > 0 && addressLimit > 0 && usernameLimit > 0 && window.seconds > 0)
    }

    fun consume(
        username: String,
        address: String
    ) {
        // Changing the username must not give new tries, each of which costs a password hash.
        consumeKey(ipKey(address), ipLimit)
        // The address first: a try it refuses must not use up the tries of the username.
        consumeKey(addressKey(username, address), addressLimit)
        consumeKey(usernameKey(username), usernameLimit)
    }

    /** Forgets the tries of the username after a login that succeeded, and gives that try back to the address. */
    fun reset(
        username: String,
        address: String
    ) {
        limiter.delete(listOf(addressKey(username, address), usernameKey(username)))
        // The other tries of the address stay: one account must not clear the tries on the others.
        limiter.giveBack(ipKey(address))
    }

    private fun consumeKey(
        key: String,
        limit: Int
    ) {
        limiter.consume(key, limit, window.seconds)
    }

    private fun ipKey(address: String) = "admin:login:ip:${AdminTokens.hash(address)}"

    private fun addressKey(
        username: String,
        address: String
    ) = "admin:login:address:${AdminTokens.hash("$username\n$address")}"

    private fun usernameKey(username: String) = "admin:login:username:${AdminTokens.hash(username)}"
}
