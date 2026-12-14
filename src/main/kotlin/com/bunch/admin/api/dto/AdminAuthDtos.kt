package com.bunch.admin.api.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class AdminLoginRequest(
    @field:NotBlank
    @field:Size(max = 64)
    val username: String,

    @field:NotBlank
    @field:Size(max = 72)
    val password: String
) {
    // The password must not end up in a log by the text of the request.
    override fun toString(): String = "AdminLoginRequest"
}

/** The answer of the login and of the profile. The session token is not here: it is a cookie scripts cannot read. */
data class AdminProfileResponse(
    val username: String,
    val profileImageUrl: String?
)
