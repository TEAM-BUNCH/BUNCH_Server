package com.bunch.admin.application

import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.global.security.AdminAccountCheck
import org.springframework.stereotype.Component

@Component
class AdminAccountExistence(private val accounts: AdminAccountRepository) : AdminAccountCheck {
    override fun exists(adminId: Long): Boolean = accounts.existsById(adminId)
}
