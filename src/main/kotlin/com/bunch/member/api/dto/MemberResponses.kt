package com.bunch.member.api.dto

import com.bunch.bunch.api.dto.BunchResponse
import com.bunch.social.api.dto.BunchSocialCard
import com.bunch.social.api.dto.FollowState

data class MemberResponse(
    val memberId: Long,
    val nickname: String?,
    val imageUrl: String?,
    val defaultBunch: BunchResponse?
)

data class MemberSocialProfileResponse(
    val memberId: Long,
    val nickname: String?,
    val imageUrl: String?,
    val currentBunchId: Long?,
    val bunches: List<MemberSocialBunchItem>
)

data class MemberSocialBunchItem(
    val bunch: BunchSocialCard,
    val followState: FollowState,
    val followId: Long?,
    val showFollowButton: Boolean
)
