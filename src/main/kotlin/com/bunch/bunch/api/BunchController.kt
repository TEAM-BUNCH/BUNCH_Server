package com.bunch.bunch.api

import com.bunch.bunch.api.dto.BunchDeletionRequest
import com.bunch.bunch.api.dto.BunchProfileRequest
import com.bunch.bunch.api.dto.CreateBunchRequest
import com.bunch.bunch.api.dto.ValidateBunchIntroductionRequest
import com.bunch.bunch.application.BunchDeletionService
import com.bunch.bunch.application.BunchListService
import com.bunch.bunch.application.BunchProfileService
import com.bunch.bunch.application.BunchService
import com.bunch.global.common.ApiResponse
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
class BunchController(
    private val bunches: BunchService,
    private val profiles: BunchProfileService,
    private val deletions: BunchDeletionService,
    private val lists: BunchListService
) {
    @GetMapping("/bunches/name-availability")
    fun nameAvailability(
        @AuthenticationPrincipal userId: String,
        @RequestParam name: String,
        @RequestParam(required = false) excludeBunchId: Long?
    ) = ApiResponse.ok(bunches.nameAvailability(userId.toLong(), name, excludeBunchId))

    @PostMapping("/bunches/introduction-validation")
    fun validateIntroduction(
        @AuthenticationPrincipal userId: String,
        @RequestBody request: ValidateBunchIntroductionRequest
    ): ApiResponse<Unit> {
        bunches.validateIntroduction(userId.toLong(), request.introduction)
        return ApiResponse.empty(Unit)
    }

    @PostMapping("/bunches")
    fun create(
        @AuthenticationPrincipal userId: String,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: CreateBunchRequest
    ) = ApiResponse.ok(bunches.create(userId.toLong(), key, request))

    @GetMapping("/members/me/bunches")
    fun list(
        @AuthenticationPrincipal memberId: String
    ) = ApiResponse.ok(lists.list(memberId.toLong()))

    @PutMapping("/bunches/{bunchId}/profile", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun updateProfile(
        @AuthenticationPrincipal memberId: String,
        @PathVariable bunchId: Long,
        @RequestHeader("Idempotency-Key") requestKey: UUID,
        @RequestPart("profile") request: BunchProfileRequest,
        @RequestPart("photo", required = false) photo: MultipartFile?
    ) = ApiResponse.ok(profiles.update(memberId.toLong(), bunchId, requestKey, request, photo))

    @PutMapping("/bunches/{id}/profile-image", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun updateImage(
        @AuthenticationPrincipal userId: String,
        @PathVariable id: Long,
        @RequestPart photo: MultipartFile
    ) = ApiResponse.ok(bunches.updateProfileImage(userId.toLong(), id, photo))

    @DeleteMapping("/bunches/{id}/profile-image")
    fun resetImage(
        @AuthenticationPrincipal userId: String,
        @PathVariable id: Long
    ) = ApiResponse.ok(bunches.resetProfileImage(userId.toLong(), id))

    @PutMapping("/bunches/{id}/last-used")
    fun lastUsed(
        @AuthenticationPrincipal userId: String,
        @PathVariable id: Long
    ): ApiResponse<Unit> {
        bunches.updateLastUsed(userId.toLong(), id)
        return ApiResponse.empty(Unit)
    }

    @PostMapping("/bunches/{bunchId}/deletion")
    fun delete(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long,
        @RequestHeader("Idempotency-Key") requestKey: UUID,
        @RequestBody request: BunchDeletionRequest
    ) = ApiResponse.ok(
        deletions.delete(userId.toLong(), bunchId, requestKey, request)
    )
}
