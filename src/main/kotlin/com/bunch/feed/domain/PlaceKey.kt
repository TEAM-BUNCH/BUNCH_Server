package com.bunch.feed.domain

/**
 * The place an advertisement introduces, as the identity every BUNCH SPOT rule counts by (feed 6.1.5).
 * Hiding and showing are remembered with this value as it was at that time, never read again through the
 * advertisement, because an operator may move an advertisement to another place later.
 */
data class PlaceKey(
    val provider: String,
    val externalId: String
)
