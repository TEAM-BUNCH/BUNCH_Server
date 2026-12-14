package com.bunch.bundle.api

import com.bunch.bundle.api.dto.BundleLocationIntentRequest
import com.bunch.bundle.api.dto.BundleLocationsRequest
import com.bunch.bundle.api.dto.BundleParticipantRequest
import com.bunch.bundle.api.dto.BundlePhotoChangesRequest
import com.bunch.bundle.api.dto.BundlePhotoPickRequest
import com.bunch.bundle.api.dto.BundleTextRequest
import com.bunch.bundle.api.dto.MoveBundlePhotoRequest
import com.bunch.bundle.api.support.BundleControllerSupport.actor
import com.bunch.bundle.api.support.BundleControllerSupport.correlation
import com.bunch.bundle.api.support.BundleControllerSupport.userId
import com.bunch.bundle.application.BundleLocationService
import com.bunch.bundle.application.BundlePhotoPickService
import com.bunch.bundle.application.BundleService
import com.bunch.global.common.ApiResponse
import jakarta.validation.Valid
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1/bunches/{bunchId}/bundles")
class BundleCollaborationController(
    private val bundles: BundleService,
    private val locations: BundleLocationService,
    private val picks: BundlePhotoPickService
) {
    @GetMapping("/{bundleId}/locations")
    fun getLocations(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long
    ) = ApiResponse.ok(locations.get(userId(authentication), bunchId, bundleId))

    @PutMapping("/{bundleId}/locations")
    fun saveDraftLocations(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleLocationsRequest
    ) = ApiResponse.ok(
        locations.saveDraft(actor(authentication), bunchId, bundleId, request, correlation(requestId))
    )

    @PostMapping("/{bundleId}/locations/intents")
    fun applyLocationIntent(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @Valid
        @RequestBody request: BundleLocationIntentRequest
    ) = ApiResponse.ok(
        locations.applyIntent(actor(authentication), bunchId, bundleId, request, correlation(requestId))
    )

    @PutMapping("/{bundleId}/comments/me")
    fun comment(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleTextRequest
    ) = ApiResponse.ok(bundles.comment(actor(authentication), bunchId, bundleId, request, correlation(requestId)))

    @PostMapping("/{bundleId}/participants")
    fun addParticipant(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleParticipantRequest
    ) = ApiResponse.ok(
        bundles.addParticipant(actor(authentication), bunchId, bundleId, request.memberId, correlation(requestId))
    )

    @DeleteMapping("/{bundleId}/participants/{memberId}")
    fun removeParticipant(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @PathVariable memberId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?
    ) = ApiResponse.ok(bundles.removeParticipant(actor(authentication), bunchId, bundleId, memberId, correlation(requestId)))

    @PostMapping("/{bundleId}/leave")
    fun leave(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?
    ) = ApiResponse.ok(bundles.leave(actor(authentication), bunchId, bundleId, correlation(requestId)))

    @PostMapping("/{bundleId}/photos/changes")
    fun changePhotos(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: BundlePhotoChangesRequest
    ) = ApiResponse.ok(bundles.changePhotos(actor(authentication), bunchId, bundleId, key, request))

    @PostMapping("/{bundleId}/photos/{photoId}/move")
    fun move(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @PathVariable photoId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: MoveBundlePhotoRequest
    ) = ApiResponse.ok(
        bundles.move(actor(authentication), bunchId, bundleId, photoId, request, correlation(requestId))
    )

    @PutMapping("/{bundleId}/photos/{photoId}/pick")
    fun pick(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @PathVariable photoId: Long,
        @RequestBody request: BundlePhotoPickRequest
    ) = ApiResponse.ok(picks.save(userId(authentication), bunchId, bundleId, photoId, request))
}
