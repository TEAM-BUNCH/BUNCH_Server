package com.bunch.feed.api

import com.bunch.feed.application.AdvertisementService
import com.bunch.global.common.ApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/feed/advertisements/{advertisementId}")
class AdvertisementController(private val advertisements: AdvertisementService) {
    @GetMapping
    fun read(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long) =
        ApiResponse.ok(advertisements.read(userId.toLong(), advertisementId))

    @PutMapping("/pin")
    fun pin(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long) =
        ApiResponse.ok(advertisements.pin(userId.toLong(), advertisementId))

    @PutMapping("/like")
    fun like(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long) =
        ApiResponse.ok(advertisements.like(userId.toLong(), advertisementId))

    @DeleteMapping("/like")
    fun unlike(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long) =
        ApiResponse.ok(advertisements.unlike(userId.toLong(), advertisementId))

    @PostMapping("/impressions")
    fun impression(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long): ApiResponse<Unit> {
        advertisements.recordImpression(userId.toLong(), advertisementId)
        return ApiResponse.empty(Unit)
    }

    @PostMapping("/clicks")
    fun click(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long): ApiResponse<Unit> {
        advertisements.recordClick(userId.toLong(), advertisementId)
        return ApiResponse.empty(Unit)
    }

    @PutMapping("/hide")
    fun hide(@AuthenticationPrincipal userId: String, @PathVariable advertisementId: Long): ApiResponse<Unit> {
        advertisements.hide(userId.toLong(), advertisementId)
        return ApiResponse.empty(Unit)
    }
}
