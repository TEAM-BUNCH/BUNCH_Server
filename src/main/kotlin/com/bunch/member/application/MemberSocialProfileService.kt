package com.bunch.member.application

import com.bunch.global.image.ImageUrls
import com.bunch.bunch.domain.Bunch
import com.bunch.social.domain.BunchFollowRepository
import com.bunch.social.api.dto.BunchSocialCard
import com.bunch.social.api.dto.FollowResult
import com.bunch.social.application.FeedAccessService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.member.domain.MemberBunchNameComparator
import com.bunch.member.domain.MemberSocialProfileRepository
import com.bunch.member.api.dto.MemberSocialBunchItem
import com.bunch.member.api.dto.MemberSocialProfileResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class MemberSocialProfileService(
    private val imageUrls: ImageUrls,
    private val access: FeedAccessService,
    private val profiles: MemberSocialProfileRepository,
    private val follows: BunchFollowRepository
) {
    fun get(userId: Long, memberId: Long): MemberSocialProfileResponse {
        val viewer = access.viewer(userId)
        if (memberId <= 0) throw BusinessException(ErrorCode.INVALID_INPUT)
        val member = profiles.findPublicMember(memberId) ?: throw BusinessException(ErrorCode.USER_NOT_FOUND)
        val bunches = profiles.findVisibleActiveBunches(memberId, viewer.currentBunchId)
            .sortedWith(compareBy<Bunch, String>(MemberBunchNameComparator) { it.name }.thenBy { it.id })
        val relations = if (viewer.currentBunchId != null && bunches.isNotEmpty()) {
            follows.findAllByFollowerBunchIdAndFollowedBunchIdIn(viewer.currentBunchId, bunches.map { it.id })
                .associateBy { it.followedBunchId }
        } else {
            emptyMap()
        }
        return MemberSocialProfileResponse(
            member.id,
            member.nickname,
            imageUrls.profile(member.imageKey),
            viewer.currentBunchId,
            bunches.map { bunch ->
                val relation = FollowResult.from(relations[bunch.id])
                MemberSocialBunchItem(
                    BunchSocialCard.from(bunch, imageUrls.profile(bunch.imageKey)),
                    relation.followState,
                    relation.followId,
                    viewer.currentBunchId != bunch.id
                )
            }
        )
    }
}
