package com.bunch.social.api.dto

data class RecentBunchSearchItem(
    val bunch: BunchSocialCard,
    val introduction: String
)

data class RecentBunchSearchList(val items: List<RecentBunchSearchItem>)

enum class RecommendationReasonType {
    FOLLOWED_BY_ONE,
    FOLLOWED_BY_MANY,
    MEMBER_IN,
    RECENT_BUNDLE
}

/** The reason as facts for the app, and as the sentence of feed 6.4.3 detail 3. Only the facts of its type are set. */
data class RecommendationReason(
    val type: RecommendationReasonType,
    val message: String,
    val bunchName: String? = null,
    val count: Int? = null,
    val nickname: String? = null
)

data class RecommendedBunchItem(
    val bunch: BunchSocialCard,
    val introduction: String,
    val followState: FollowState,
    val followId: Long?,
    val reason: RecommendationReason
)

data class RecommendedBunchList(val items: List<RecommendedBunchItem>)
