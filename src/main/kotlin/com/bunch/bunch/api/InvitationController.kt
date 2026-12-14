package com.bunch.bunch.api

import com.bunch.bunch.api.dto.InvitationRequest
import com.bunch.bunch.application.InvitationService
import com.bunch.global.common.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
class InvitationController(private val invitations: InvitationService) {
    @PostMapping("/bunches/{id}/invitations")
    fun issue(
        @AuthenticationPrincipal userId: String,
        @PathVariable id: Long
    ) = ApiResponse.ok(invitations.issue(userId.toLong(), id))

    @GetMapping("/invitations/{token}")
    fun preview(
        @PathVariable token: String,
        request: HttpServletRequest
    ) = ApiResponse.ok(invitations.publicPreview(token, request.remoteAddr))

    @PostMapping("/invitations/verify")
    fun verify(
        @AuthenticationPrincipal userId: String,
        @RequestBody request: InvitationRequest
    ) = ApiResponse.ok(invitations.verify(userId.toLong(), request.invitation))

    @PostMapping("/invitations/join")
    fun join(
        @AuthenticationPrincipal userId: String,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: InvitationRequest
    ) = ApiResponse.ok(invitations.join(userId.toLong(), key, request.invitation))
}
