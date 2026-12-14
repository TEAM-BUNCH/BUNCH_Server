package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

/**
 * The base of the admin tests that need a signed-in administrator. The administrator and the session are made the
 * first time a test asks for the cookie, without the login, and are removed after the test.
 */
abstract class AdminIntegrationSupport : BunchIntegrationSupport() {
    @Autowired
    private lateinit var adminAccounts: AdminAccountRepository

    @Autowired
    private lateinit var adminSessions: AdminSessionRedisRepository

    protected var admin: AdminAccount? = null
    private var adminToken: String? = null

    // Runs after the own cleanup of a test class, which removes the rows that point at the administrator.
    @AfterEach
    fun removeSignedInAdmin() {
        adminToken?.let { adminSessions.delete(AdminTokens.hash(it)) }
        admin?.let(adminAccounts::delete)
    }

    protected fun adminCookie(): Cookie {
        adminToken?.let { return Cookie(AdminSessionCookie.NAME, it) }
        val account = adminAccounts.saveAndFlush(
            AdminAccount(username = "admin-${UUID.randomUUID()}", passwordHash = "not-used")
        )
        val created = AdminTokens.generate()
        adminSessions.create(AdminTokens.hash(created), account.id)
        admin = account
        adminToken = created
        return Cookie(AdminSessionCookie.NAME, created)
    }
}
