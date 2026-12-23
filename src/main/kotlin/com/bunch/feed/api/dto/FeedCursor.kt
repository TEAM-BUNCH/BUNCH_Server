package com.bunch.feed.api.dto

import com.bunch.feed.domain.FeedSegment
import java.time.Instant

data class FeedCursor(
    val version: Int = 1,
    val anchorTime: Instant,
    val segment: FeedSegment,
    val lastTime: Instant?,
    val lastId: Long?,
    val viewerId: Long,
    val currentBunchId: Long?,
    val membershipContext: String,
    val followingContext: String,
    val followingSeen: Boolean = false,
    val bundleCount: Long = 0,
    val lastAdId: Long? = null,
    /** Places already in this feed; none is put in twice (feed 6.1.5). */
    val shownAdIds: List<Long> = emptyList()
) {
    companion object {
        /**
         * Keeps an issued token within the 4,096 characters the codec accepts. The ids are at most 19 digits, and
         * with every other field at its longest 130 of them still fit, so 100 leaves room. No more advertisements
         * are added past this. FeedCursorCodecTest holds the bound with ids of that length.
         */
        const val MAX_SHOWN_ADS = 100
    }
}
