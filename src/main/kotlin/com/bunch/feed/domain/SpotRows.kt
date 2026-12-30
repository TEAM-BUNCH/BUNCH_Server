package com.bunch.feed.domain

import com.bunch.place.domain.PlaceDetails
import java.time.Instant
import java.time.LocalDate

/** What is written in a spot. A saved one may miss any of it; a registered one misses only what is optional. */
data class SpotContent(
    val name: String?,
    val introduction: String?,
    val tags: List<String>,
    val locationGuide: String?,
    val externalLink: String?,
    val place: PlaceDetails?,
    val startDate: LocalDate?,
    val endDate: LocalDate?,
    val description: String? = null
)

/** The photo of a spot: a file that was uploaded, or the address an older advertisement was made with. */
data class SpotPhoto(
    val assetId: Long?,
    val objectKey: String?,
    val url: String?
)

data class SpotDraftRow(
    val id: Long,
    val content: SpotContent,
    val photo: SpotPhoto?,
    val createdAt: Instant,
    val updatedAt: Instant
)

/** A spot as the list shows it. */
data class SpotListRow(
    val id: Long,
    val status: SpotStatus,
    val name: String?,
    val introduction: String?,
    val locationGuide: String?,
    val photoKey: String?,
    val photoUrl: String?,
    val startDate: LocalDate?,
    val endDate: LocalDate?,
    val createdAt: Instant,
    val kokBunches: Long,
    val hiddenBunches: Long
)

/** The numbers of a spot as they were last worked out. */
data class SpotMetricsRow(
    val impressions: Long,
    val kokBunches: Long,
    val clicks: Long,
    val hiddenBunches: Long,
    val aggregatedAt: Instant
)

data class SpotChangeRow(
    val changedAt: Instant,
    val content: String
)

data class RegisteredSpotRow(
    val id: Long,
    val content: SpotContent,
    val photo: SpotPhoto,
    val active: Boolean,
    val startsAt: Instant?,
    val endsAt: Instant?,
    val stoppedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant
)
