package com.bunch.feed.domain

/** A place chosen for one slot. [startsCycle] marks the first one of a new round through all places. */
data class AdvertisementPick(
    val id: Long,
    val startsCycle: Boolean = false
)
