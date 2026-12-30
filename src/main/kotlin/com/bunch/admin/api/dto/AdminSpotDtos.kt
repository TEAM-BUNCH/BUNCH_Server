package com.bunch.admin.api.dto

import com.bunch.feed.domain.SpotSaveMode
import com.bunch.feed.domain.SpotStatus
import com.bunch.place.domain.PlaceDetails
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/** The place picked from the place search of the screen (admin specification 9.4.8). */
data class AdminSpotPlaceRequest(
    val provider: String,
    val externalId: String,
    val name: String,
    val address: String? = null
)

/** The whole form of a spot (admin specification 9.4.6~9.4.9). The photo is sent beside it. */
data class AdminSpotRequest(
    val mode: SpotSaveMode,
    val name: String? = null,
    val introduction: String? = null,
    val tags: List<String> = emptyList(),
    val locationGuide: String? = null,
    val externalLink: String? = null,
    val place: AdminSpotPlaceRequest? = null,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    /** The photo that was saved is taken away and no other is sent. */
    val removePhoto: Boolean = false,
    val description: String? = null,
    val photoOrder: List<String>? = null
)

data class AdminSpotResponse(
    val id: Long,
    val status: SpotStatus,
    val name: String?,
    val introduction: String?,
    val tags: List<String>,
    val locationGuide: String?,
    val externalLink: String?,
    val place: PlaceDetails?,
    val startDate: LocalDate?,
    val endDate: LocalDate?,
    val photoUrl: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** What was edited, the latest first (admin specification 9.4.13). A draft has none. */
    val changes: List<AdminSpotChange>,
    /** Null for a draft and for a spot that is still to come. */
    val performance: AdminSpotPerformance?,
    val description: String?,
    val photoUrls: List<String>,
    val photoIds: List<String>
)

/**
 * The performance of a spot (admin specification 9.4.13) as it was worked out at [aggregatedAt]. The rates are
 * percentages of the impressions and are null without one. A spot made before periods has no days.
 */
data class AdminSpotPerformance(
    val startDate: LocalDate?,
    /** The last day that is counted: today, or the day it ended or was stopped. */
    val lastDate: LocalDate?,
    val elapsedDays: Long?,
    val impressions: Long,
    val dailyAverageImpressions: Long?,
    val kokBunches: Long,
    val kokRate: BigDecimal?,
    val clicks: Long,
    val clickRate: BigDecimal?,
    val hiddenBunches: Long,
    val hiddenRate: BigDecimal?,
    /** Null until the numbers of the spot were worked out for the first time. */
    val aggregatedAt: Instant?
)

/** The kind of a line of the history. Only an edit is written down (admin specification 9.4.13). */
enum class AdminSpotChangeType {
    EDIT
}

data class AdminSpotChange(
    val changedAt: Instant,
    val type: AdminSpotChangeType,
    val content: String
)

/** A row of the list (admin specification 9.4.4). What a draft does not have yet is null. */
data class AdminSpotListItem(
    val id: Long,
    val status: SpotStatus,
    val name: String?,
    val introduction: String?,
    val photoUrl: String?,
    val locationGuide: String?,
    val startDate: LocalDate?,
    val endDate: LocalDate?,
    /** When it was registered; for a draft, when it was first saved. */
    val createdAt: Instant,
    /** The bunches that kok-ed its place and that hid it; null for a draft and for a spot still to come. */
    val kokBunches: Long?,
    val hiddenBunches: Long?
)

/** The number of spots behind each tab, whatever is searched for (admin specification 9.4.2). */
data class AdminSpotTabCounts(
    val all: Long,
    val live: Long,
    val scheduled: Long,
    val draft: Long,
    val ended: Long
)

data class AdminSpotListResponse(
    val items: List<AdminSpotListItem>,
    val totalCount: Long,
    val tabCounts: AdminSpotTabCounts,
    val page: Int,
    val size: Int
)
