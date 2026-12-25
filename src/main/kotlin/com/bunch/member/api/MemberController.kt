package com.bunch.member.api

import com.bunch.global.common.ApiResponse
import com.bunch.global.security.requireSessionId
import com.bunch.member.api.dto.AdditionalInfoConsentRequest
import com.bunch.member.api.dto.MemberProfileRequest
import com.bunch.member.api.dto.MemberResponse
import com.bunch.member.api.dto.MemberSuspensionResponse
import com.bunch.member.api.dto.WithdrawalRequest
import com.bunch.member.application.AdditionalInfoService
import com.bunch.member.application.MemberProfileService
import com.bunch.member.application.MemberService
import com.bunch.member.application.MemberSocialProfileService
import com.bunch.member.application.MemberWithdrawalCoordinator
import com.bunch.member.application.MemberWithdrawalService
import jakarta.validation.Valid
import org.springframework.http.MediaType
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

@RestController
@RequestMapping("/api/v1/members")
class MemberController(
    private val members: MemberService,
    private val profiles: MemberSocialProfileService,
    private val profileEdits: MemberProfileService,
    private val additionalInfos: AdditionalInfoService,
    private val withdrawals: MemberWithdrawalService,
    private val coordinator: MemberWithdrawalCoordinator
) {
    @GetMapping("/me")
    fun me(
        @AuthenticationPrincipal memberId: String,
        authentication: Authentication
    ) = ApiResponse.ok(
        members.get(memberId.toLong(), authentication.requireSessionId())
    )

    @GetMapping("/me/suspension")
    fun suspension(
        @AuthenticationPrincipal memberId: String,
        authentication: Authentication
    ): ApiResponse<MemberSuspensionResponse?> = ApiResponse.ok(
        members.getSuspension(memberId.toLong(), authentication.requireSessionId())
    )

    @PutMapping("/me/profile", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun updateProfile(
        @AuthenticationPrincipal memberId: String,
        authentication: Authentication,
        @RequestPart("profile") request: MemberProfileRequest,
        @RequestPart("photo", required = false) photo: MultipartFile?
    ): ApiResponse<MemberResponse> {
        profileEdits.update(memberId.toLong(), request, photo)
        return ApiResponse.ok(
            members.get(memberId.toLong(), authentication.requireSessionId())
        )
    }

    @GetMapping("/me/additional-info")
    fun readAdditionalInfo(
        @AuthenticationPrincipal memberId: String
    ) = ApiResponse.ok(additionalInfos.get(memberId.toLong()))

    @PutMapping("/me/additional-info-consent")
    fun changeAdditionalInfoConsent(
        @AuthenticationPrincipal memberId: String,
        @Valid
        @RequestBody
        request: AdditionalInfoConsentRequest
    ) = ApiResponse.ok(additionalInfos.change(memberId.toLong(), request))

    @GetMapping("/{memberId}/social-profile")
    fun get(
        @AuthenticationPrincipal userId: String,
        @PathVariable memberId: Long
    ) = ApiResponse.ok(profiles.get(userId.toLong(), memberId))

    @GetMapping("/me/withdrawal/check")
    fun checkWithdrawal(
        @AuthenticationPrincipal memberId: String
    ) = ApiResponse.ok(withdrawals.check(memberId.toLong()))

    @PostMapping("/me/withdrawal")
    fun withdraw(
        @AuthenticationPrincipal memberId: String,
        @Valid @RequestBody(required = false) request: WithdrawalRequest?
    ): ApiResponse<Unit> {
        coordinator.withdraw(memberId.toLong(), request?.appleAuthorizationCode)
        return ApiResponse.empty(Unit)
    }
}
