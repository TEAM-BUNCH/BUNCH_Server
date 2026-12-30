package com.bunch.social.api

import com.bunch.global.common.ApiResponse
import com.bunch.social.application.BunchRecentSearchService
import com.bunch.social.application.BunchRecommendationService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/bunches")
class BunchDiscoveryController(
    private val recentSearches: BunchRecentSearchService,
    private val recommendations: BunchRecommendationService
) {
    @GetMapping("/recent-searches")
    fun recent(
        @AuthenticationPrincipal userId: String
    ) = ApiResponse.ok(recentSearches.list(userId.toLong()))

    @PutMapping("/recent-searches/{bunchId}")
    fun save(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long
    ): ApiResponse<Unit> {
        recentSearches.save(userId.toLong(), bunchId)
        return ApiResponse.empty(Unit)
    }

    @DeleteMapping("/recent-searches/{bunchId}")
    fun delete(
        @AuthenticationPrincipal userId: String,
        @PathVariable bunchId: Long
    ): ApiResponse<Unit> {
        recentSearches.delete(userId.toLong(), bunchId)
        return ApiResponse.empty(Unit)
    }

    @DeleteMapping("/recent-searches")
    fun deleteAll(
        @AuthenticationPrincipal userId: String
    ): ApiResponse<Unit> {
        recentSearches.deleteAll(userId.toLong())
        return ApiResponse.empty(Unit)
    }

    @GetMapping("/recommendations")
    fun recommend(
        @AuthenticationPrincipal userId: String
    ) = ApiResponse.ok(recommendations.recommend(userId.toLong()))
}
