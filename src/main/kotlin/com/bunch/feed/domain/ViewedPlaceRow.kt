package com.bunch.feed.domain

/** A place stored in `feed_advertisement_views`: one the member was shown. */
interface ViewedPlaceRow {
    val provider: String
    val externalId: String
}
