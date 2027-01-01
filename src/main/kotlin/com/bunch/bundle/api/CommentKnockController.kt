package com.bunch.bundle.api

import com.bunch.bundle.api.dto.CommentKnockRequest
import com.bunch.bundle.api.support.BundleControllerSupport.userId
import com.bunch.bundle.application.CommentKnockService
import com.bunch.global.common.ApiResponse
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1/bunches/{bunchId}/bundles/{bundleId}/knocks")
class CommentKnockController(private val knocks: CommentKnockService) {
    @GetMapping
    fun members(authentication: Authentication, @PathVariable bunchId: Long, @PathVariable bundleId: Long) =
        ApiResponse.ok(knocks.members(userId(authentication), bunchId, bundleId))

    @PostMapping
    fun send(
        authentication: Authentication,
        @PathVariable bunchId: Long,
        @PathVariable bundleId: Long,
        @RequestHeader("Idempotency-Key") key: UUID,
        @RequestBody request: CommentKnockRequest
    ) = ApiResponse.ok(knocks.send(userId(authentication), bunchId, bundleId, key, request))
}
