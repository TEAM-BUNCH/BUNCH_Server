package com.bunch.admin.api

import com.bunch.admin.api.support.AdminClientAddress
import com.bunch.admin.api.support.AdminResponses
import com.bunch.admin.api.support.AdminResponses.noStore
import com.bunch.admin.api.dto.AdminLoginRequest
import com.bunch.admin.api.dto.AdminLoginResponse
import com.bunch.admin.api.dto.AdminProfileResponse
import com.bunch.admin.application.AdminAuthService
import com.bunch.global.common.ApiResponse
import com.bunch.global.security.AdminPrincipal
import com.bunch.global.security.AdminSessionCookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/admin")
class AdminAuthController(
    private val auth: AdminAuthService,
    private val sessionCookie: AdminSessionCookie
) {
    @PostMapping("/auth/login")
    fun login(
        @Valid
        @RequestBody
        body: AdminLoginRequest,
        request: HttpServletRequest
    ): ResponseEntity<ApiResponse<AdminLoginResponse>> {
        val result = auth.login(body.username, body.password, AdminClientAddress.of(request))
        // The token goes to the browser as a cookie only: the body does not carry it.
        return noStore(result.response, sessionCookie.issue(result.token))
    }

    @PostMapping("/auth/logout")
    fun logout(
        @AuthenticationPrincipal
        admin: AdminPrincipal
    ): ResponseEntity<ApiResponse<Unit?>> {
        auth.logout(admin.tokenHash)
        return noStore(null, sessionCookie.clear())
    }

    @GetMapping("/me")
    fun me(
        @AuthenticationPrincipal
        admin: AdminPrincipal
    ): ResponseEntity<ApiResponse<AdminProfileResponse>> = noStore(auth.profile(admin.adminId))
}
