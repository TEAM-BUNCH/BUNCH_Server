package com.bunch.member.api

import com.bunch.global.common.ApiResponse
import com.bunch.global.security.requireSessionId
import com.bunch.member.api.dto.RegistrationRequest
import com.bunch.member.application.OnboardingService
import com.bunch.member.application.RegistrationService
import jakarta.validation.Valid
import org.springframework.http.MediaType
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

@RestController
@RequestMapping("/api/v1/members")
class RegistrationController(
    private val registrations: RegistrationService,
    private val onboarding: OnboardingService
) {
    @GetMapping("/nickname-availability")
    fun nickname(
        @AuthenticationPrincipal memberId: String,
        @RequestParam nickname: String
    ) = ApiResponse.ok(registrations.nicknameAvailable(memberId.toLong(), nickname))

    @PostMapping("/me/registration", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun complete(
        @AuthenticationPrincipal memberId: String,
        @Valid @RequestPart("profile") profile: RegistrationRequest,
        @RequestPart("photo", required = false) photo: MultipartFile?
    ) = ApiResponse.ok(registrations.complete(memberId.toLong(), profile, photo))

    @GetMapping("/me/onboarding")
    fun onboarding(
        @AuthenticationPrincipal memberId: String,
        authentication: Authentication
    ) = ApiResponse.ok(onboarding.get(memberId.toLong(), authentication.requireSessionId()))
}
