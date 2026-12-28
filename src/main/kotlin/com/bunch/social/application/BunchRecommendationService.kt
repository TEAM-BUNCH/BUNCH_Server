package com.bunch.social.application

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.global.image.ImageUrls
import com.bunch.social.api.dto.BunchSocialCard
import com.bunch.social.api.dto.FollowResult
import com.bunch.social.api.dto.RecommendationReason
import com.bunch.social.api.dto.RecommendationReasonType
import com.bunch.social.api.dto.RecommendedBunchItem
import com.bunch.social.api.dto.RecommendedBunchList
import com.bunch.social.domain.BunchFollowRepository
import com.bunch.social.domain.BunchRecommendationRepository
import com.bunch.social.domain.FollowedByLink
import com.bunch.social.domain.MemberRelationLink
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.util.Random

@Service
class BunchRecommendationService(
    private val access: BunchSocialAccessService,
    private val recommendations: BunchRecommendationRepository,
    private val cards: BunchFollowRepository,
    private val imageUrls: ImageUrls,
    private val clock: Clock,
    private val suspensions: BunchSuspensionGuard
) {
    // Chosen anew at every call and kept nowhere (feed 6.4.3 logic 5). java.util.Random works on the slim runtime too.
    @Transactional(readOnly = true)
    fun recommend(userId: Long, random: Random = Random()): RecommendedBunchList {
        // Without a bunch nothing is followed and no member is shared, so only the recent bundles fill the list.
        val currentId = access.current(userId)?.bunch?.id
        // Nothing of the search screen is answered in the name of a suspended bunch (feed 6.4.1).
        currentId?.let(suspensions::requireNotSuspended)
        val viewerBunchId = currentId ?: NO_BUNCH
        val known = recommendations.findKnown(viewerBunchId)
        val followedBy = if (known.isEmpty()) emptyMap() else
            recommendations.findFollowedBy(viewerBunchId, known).groupBy { it.candidateId }
        val memberRelations = if (known.isEmpty()) emptyMap() else
            recommendations.findMemberRelations(viewerBunchId, known).groupBy { it.candidateId }

        // More bunches that follow it come first, a bunch known only by a member comes after, ties are random.
        val chosen = known.shuffled(random)
            .sortedByDescending { followedBy[it]?.size ?: 0 }
            .take(MAX_RECOMMENDED)
        val filled = if (chosen.size < MAX_RECOMMENDED) {
            val since = clock.instant().minus(Duration.ofDays(RECENT_DAYS))
            recommendations.findRecentlyPublished(viewerBunchId, since)
                .filter { it !in chosen }
                .shuffled(random)
                .take(MAX_RECOMMENDED - chosen.size)
        } else {
            emptyList()
        }

        val ids = chosen + filled
        if (ids.isEmpty()) return RecommendedBunchList(emptyList())
        val bunches = cards.findCardBunches(ids).associateBy { it.id }
        val notFollowed = FollowResult.from(null)
        // A bunch deleted after it was chosen has no card any more, so it is left out instead of failing the list.
        val items = ids.mapNotNull { id ->
            val bunch = bunches[id] ?: return@mapNotNull null
            RecommendedBunchItem(
                bunch = BunchSocialCard.from(bunch, imageUrls.profile(bunch.imageKey)),
                introduction = bunch.introduction,
                followState = notFollowed.followState,
                followId = notFollowed.followId,
                reason = reason(followedBy[id].orEmpty(), memberRelations[id].orEmpty())
            )
        }
        return RecommendedBunchList(items)
    }

    // Only one reason is given, in the order of feed 6.4.3 detail 3.
    private fun reason(followedBy: List<FollowedByLink>, members: List<MemberRelationLink>): RecommendationReason =
        when {
            followedBy.size == 1 -> {
                val name = followedBy.single().middleBunchName
                RecommendationReason(
                    type = RecommendationReasonType.FOLLOWED_BY_ONE,
                    message = "$name 번치가 팔로우해요",
                    bunchName = name
                )
            }
            followedBy.size > 1 -> RecommendationReason(
                type = RecommendationReasonType.FOLLOWED_BY_MANY,
                message = "팔로우한 번치 ${followedBy.size}곳이 팔로우해요",
                count = followedBy.size
            )
            members.isNotEmpty() -> {
                val nickname = members.first().nickname
                RecommendationReason(
                    type = RecommendationReasonType.MEMBER_IN,
                    message = "${nickname}님이 속한 번치예요",
                    nickname = nickname
                )
            }
            else -> RecommendationReason(
                type = RecommendationReasonType.RECENT_BUNDLE,
                message = "최근에 새 번들을 올렸어요"
            )
        }

    private companion object {
        const val MAX_RECOMMENDED = 3
        const val RECENT_DAYS = 14L
        const val NO_BUNCH = -1L
    }
}
