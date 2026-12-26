package com.bunch.bundle.api

import com.bunch.bundle.api.dto.BundleDateRequest
import com.bunch.bundle.api.dto.BundleTextRequest
import com.bunch.bundle.api.dto.BundleTitleCrdtRequest
import com.bunch.bundle.api.dto.BundleVisibilityRequest
import com.bunch.bundle.api.dto.CreateBundleRequest
import com.bunch.bundle.api.dto.EditPublishedBundleRequest
import com.bunch.bundle.api.dto.PublishBundleRequest
import com.bunch.bundle.api.support.BundleControllerSupport.actor
import com.bunch.bundle.api.support.BundleControllerSupport.correlation
import com.bunch.bundle.api.support.BundleControllerSupport.userId
import com.bunch.bundle.application.BundlePresenceService
import com.bunch.bundle.application.BundleService
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.common.ApiResponse
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1/bunches/{bunchId}/bundles")
class BundleController(
    private val bundles: BundleService,
    private val presence: BundlePresenceService
) {
    @PostMapping
    fun create(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: CreateBundleRequest
    ) = ApiResponse.ok(bundles.create(actor(authentication), bunchId, key, request))

    @GetMapping
    fun list(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @RequestParam status: BundleStatus,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int
    ) = ApiResponse.ok(bundles.list(userId(authentication), bunchId, status, page, size))

    @GetMapping("/summary")
    fun summary(authentication: Authentication, @PathVariable bunchId: Long) =
        ApiResponse.ok(bundles.summary(userId(authentication), bunchId))

    @GetMapping("/{bundleId}")
    fun get(authentication: Authentication, @PathVariable bunchId: Long, @PathVariable bundleId: Long) =
        ApiResponse.ok(bundles.get(userId(authentication), bunchId, bundleId))

    @GetMapping("/{bundleId}/presence")
    fun presence(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long
    ) = ApiResponse.ok(presence.get(userId(authentication), bunchId, bundleId))

    @PatchMapping("/{bundleId}/title/crdt")
    fun mergeTitle(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleTitleCrdtRequest
    ) = ApiResponse.ok(
        bundles.mergeTitle(actor(authentication), bunchId, bundleId, request.state, correlation(requestId))
    )

    @PutMapping("/{bundleId}/title")
    fun title(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleTextRequest
    ) = ApiResponse.ok(bundles.title(actor(authentication), bunchId, bundleId, request, correlation(requestId)))

    @PutMapping("/{bundleId}/visibility")
    fun visibility(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleVisibilityRequest
    ) = ApiResponse.ok(bundles.visibility(actor(authentication), bunchId, bundleId, request, correlation(requestId)))

    @PutMapping("/{bundleId}/date")
    fun date(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: BundleDateRequest
    ) = ApiResponse.ok(bundles.date(actor(authentication), bunchId, bundleId, request, correlation(requestId)))

    @PostMapping("/{bundleId}/publish/validate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun validatePublish(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: PublishBundleRequest
    ) {
        bundles.validatePublish(actor(authentication), bunchId, bundleId, key, request)
    }

    @PostMapping("/{bundleId}/publish")
    fun publish(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: PublishBundleRequest
    ) = ApiResponse.ok(bundles.publish(actor(authentication), bunchId, bundleId, key, request))

    @PutMapping("/{bundleId}/published")
    fun editPublished(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?,
        @RequestBody request: EditPublishedBundleRequest
    ) = ApiResponse.ok(bundles.editPublished(actor(authentication), bunchId, bundleId, request, correlation(requestId)))

    @DeleteMapping("/{bundleId}")
    fun delete(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("X-Request-Id", required = false) requestId: UUID?
    ): ApiResponse<Unit> {
        bundles.delete(actor(authentication), bunchId, bundleId, correlation(requestId))
        return ApiResponse.empty(Unit)
    }
}
