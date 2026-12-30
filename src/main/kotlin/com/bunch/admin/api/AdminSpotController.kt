package com.bunch.admin.api

import com.bunch.admin.api.support.AdminResponses
import com.bunch.admin.api.support.AdminResponses.noStore
import com.bunch.admin.api.dto.AdminSpotRequest
import com.bunch.admin.application.AdminSpotListService
import com.bunch.admin.application.AdminSpotService
import com.bunch.feed.domain.SpotSearchField
import com.bunch.feed.domain.SpotSort
import com.bunch.feed.domain.SpotStatusFilter
import com.bunch.global.common.ApiResponse
import com.bunch.global.security.AdminPrincipal
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

/** BUNCH SPOT as BUNCH Admin manages it. The admin filter chain lets only an administrator in. */
@RestController
@RequestMapping("/api/v1/admin/spots")
class AdminSpotController(
    private val spots: AdminSpotService,
    private val lists: AdminSpotListService
) {
    @GetMapping
    fun list(
        @RequestParam(defaultValue = "ALL")
        status: SpotStatusFilter,
        @RequestParam(defaultValue = "ALL")
        searchField: SpotSearchField,
        @RequestParam(required = false)
        query: String?,
        @RequestParam(defaultValue = "LATEST")
        sort: SpotSort,
        @RequestParam(defaultValue = "1")
        page: Int,
        @RequestParam(defaultValue = "20")
        size: Int
    ) = noStore(lists.list(status, searchField, query, sort, page, size))

    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun create(
        @RequestPart("spot")
        request: AdminSpotRequest,
        @RequestPart("photo", required = false)
        photos: List<MultipartFile>?
    ) = noStore(spots.create(request, photos.orEmpty()))

    @PutMapping("/{spotId}", consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    fun update(
        @AuthenticationPrincipal
        admin: AdminPrincipal,
        @PathVariable
        spotId: Long,
        @RequestPart("spot")
        request: AdminSpotRequest,
        @RequestPart("photo", required = false)
        photos: List<MultipartFile>?
    ) = noStore(spots.update(admin.adminId, spotId, request, photos.orEmpty()))

    @GetMapping("/{spotId}")
    fun detail(
        @PathVariable
        spotId: Long
    ) = noStore(spots.detail(spotId))

    @PostMapping("/{spotId}/stop")
    fun stop(
        @PathVariable
        spotId: Long
    ): ResponseEntity<ApiResponse<Unit?>> {
        spots.stop(spotId)
        return noStore(null)
    }
}
