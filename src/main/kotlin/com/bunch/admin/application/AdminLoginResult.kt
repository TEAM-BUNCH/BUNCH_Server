package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminProfileResponse

/** What a login gives: the token for the cookie, and the answer for the body. */
data class AdminLoginResult(
    val token: String,
    val response: AdminProfileResponse
) {
    override fun toString(): String = "AdminLoginResult"
}
