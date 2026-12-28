package com.bunch.feed.domain

import java.io.Serializable

/** The key of [FeedFreshBundleView]: one record per member and bundle. */
data class FeedFreshBundleViewId(
    val memberId: Long = 0,
    val bundleId: Long = 0
) : Serializable
