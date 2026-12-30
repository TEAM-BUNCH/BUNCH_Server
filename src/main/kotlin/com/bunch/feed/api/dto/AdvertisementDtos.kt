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

class AdvertisementDetailResponse(
    card: AdvertisementResponse,
    val photoUrls: List<String>,
    val description: String?
) {
    val id = card.id
    val name = card.name
    val introduction = card.introduction
    val locationGuide = card.locationGuide
    val photoUrl = card.photoUrl
    val tags = card.tags
    val externalLink = card.externalLink
    val place = card.place
    val pinned = card.pinned
    val pinId = card.pinId
    val canPin = card.canPin
    val likeCount = card.likeCount
    val likedByCurrentBunch = card.likedByCurrentBunch
}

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
    /** What was chosen, already remembered as shown; the feed keeps the ids in its cursor. */
    val picks: List<AdvertisementPick> = emptyList()
)
