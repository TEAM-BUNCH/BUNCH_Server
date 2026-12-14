package com.bunch.member.api

import com.bunch.global.common.ApiResponse
import com.bunch.member.api.dto.TermsRequest
import com.bunch.member.application.TermsService
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/auth/terms")
class TermsController(private val terms: TermsService) {
    @GetMapping
    fun current(@AuthenticationPrincipal memberId: String): ApiResponse<*> =
        ApiResponse.ok(terms.current(memberId.toLong()))

    @PostMapping("/agreements")
    fun agree(
        @AuthenticationPrincipal memberId: String,
        @Valid @RequestBody request: TermsRequest
    ): ApiResponse<Unit> {
        terms.agree(memberId.toLong(), request)
        return ApiResponse.empty(Unit)
    }
}
