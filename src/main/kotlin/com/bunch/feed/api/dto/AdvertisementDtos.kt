package com.bunch.feed.api.dto

import com.bunch.feed.domain.AdvertisementPick
import com.bunch.place.domain.PlaceDetails

data class AdvertisementResponse(
    val id: Long,
    val name: String,
    val introduction: String,
    /** How to get there. An advertisement made before it was asked for has none. */
    val locationGuide: String?,
    val photoUrl: String,
    val tags: List<String>,
    val externalLink: String?,
    val place: PlaceDetails,
    val pinned: Boolean,
    val pinId: Long?,
    val canPin: Boolean,
    val likeCount: Long,
    val likedByCurrentBunch: Boolean
)

data class AdvertisementLikeResponse(
    val advertisementId: Long,
    val likeCount: Long,
    val likedByCurrentBunch: Boolean
)

data class AdvertisementPlacement(
    val afterBundle: Int,
    val advertisement: AdvertisementResponse
)

data class AdvertisementBatchResponse(
    val placements: List<AdvertisementPlacement>,
    val lastAdId: Long?,
    /** What to remember as shown; the feed saves it after assembling the page. */
    val picks: List<AdvertisementPick> = emptyList()
)
