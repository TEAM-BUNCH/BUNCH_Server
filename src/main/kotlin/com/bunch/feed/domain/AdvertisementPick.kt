package com.bunch.feed.domain

/**
 * An advertisement chosen for one slot, with the [place] it stood for when it was chosen.
 * [startsCycle] marks the first one of a new round through all places.
 */
data class AdvertisementPick(
    val id: Long,
    val place: PlaceKey,
    val startsCycle: Boolean = false
)
