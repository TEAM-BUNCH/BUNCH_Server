package com.bunch.member.api.dto

import com.bunch.bunch.api.dto.BunchResponse
import com.bunch.member.domain.MemberSuspensionInfo
import com.bunch.member.domain.MemberSuspensionType
import com.bunch.social.api.dto.BunchSocialCard
import com.bunch.social.api.dto.FollowState
import java.time.Instant

data class MemberResponse(
    val memberId: Long,
    val nickname: String?,
    val imageUrl: String?,
    val defaultBunch: BunchResponse?
)

data class MemberSuspensionResponse(
    val type: MemberSuspensionType,
    val reason: String?,
    val startedAt: Instant,
    val endsAt: Instant?
) {
    companion object {
        fun from(info: MemberSuspensionInfo) = MemberSuspensionResponse(
            type = info.type,
            reason = info.reason,
            startedAt = info.startedAt,
            endsAt = info.endsAt
        )
    }
}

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
