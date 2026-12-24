package com.bunch.feed.domain

interface AdvertisementLikeCount {
    val advertisementId: Long
    val likeCount: Long
    val likedByCurrentBunch: Boolean
}
