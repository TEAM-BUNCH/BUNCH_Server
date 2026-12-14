package com.bunch.admin.infra

import com.bunch.admin.domain.AdminAccountRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * Makes the administrator account of the settings once, as BUNCH Admin has no sign up (admin specification 9.1.1). An
 * account that is there is left as it is, so a later change of the settings does not change its password. A setting
 * that is only half there or is not a BCrypt hash makes no account and the start goes on.
 */
@Component
class AdminAccountBootstrap(
    private val accounts: AdminAccountRepository,
    @Value("\${admin.bootstrap.username:}")
    private val username: String,
    @Value("\${admin.bootstrap.password-hash:}")
    private val passwordHash: String
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun createAtStart() {
        val name = username.trim()
        if (name.isEmpty() && passwordHash.isBlank()) return

        // Neither value is logged: the hash is a secret.
        if (name.isEmpty() || name.length > MAX_USERNAME_LENGTH || !BCRYPT_HASH.matches(passwordHash)) {
            logger.warn("Admin account not created: the username or the password hash setting is not valid")
            return
        }
        if (accounts.insertIfAbsent(name, passwordHash) == 1) logger.info("Admin account created")
    }

    private companion object {
        const val MAX_USERNAME_LENGTH = 64
        val BCRYPT_HASH = Regex("\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}")
    }
}
