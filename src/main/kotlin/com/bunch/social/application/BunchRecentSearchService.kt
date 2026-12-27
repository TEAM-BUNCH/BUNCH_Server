package com.bunch.social.application

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.member.domain.MemberRepository
import com.bunch.social.api.dto.BunchSocialCard
import com.bunch.social.api.dto.RecentBunchSearchItem
import com.bunch.social.api.dto.RecentBunchSearchList
import com.bunch.social.domain.BunchFollowRepository
import com.bunch.social.domain.BunchRecentSearchRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.temporal.ChronoUnit

@Service
class BunchRecentSearchService(
    private val access: BunchSocialAccessService,
    private val feedAccess: FeedAccessService,
    private val members: MemberRepository,
    private val suspensions: BunchSuspensionGuard,
    private val recent: BunchRecentSearchRepository,
    private val cards: BunchFollowRepository,
    private val imageUrls: ImageUrls,
    private val clock: Clock
) {
    // Names, images and introductions are read now, so they are always the latest (feed 6.4.2 logic 5).
    @Transactional(readOnly = true)
    fun list(userId: Long): RecentBunchSearchList {
        val currentId = access.current(userId)?.bunch?.id ?: return RecentBunchSearchList(emptyList())
        // Nothing of the search screen is answered in the name of a suspended bunch (feed 6.4.1).
        suspensions.requireNotSuspended(currentId)
        val ids = recent.findTargetIds(userId, currentId)
        val listed = reachable(currentId, ids)
        if (listed.isEmpty()) return RecentBunchSearchList(emptyList())
        val bunches = cards.findCardBunches(listed).associateBy { it.id }
        // A bunch deleted after it was found visible has no card any more, so it is left out instead of failing.
        val items = ids.filter { it in listed }.mapNotNull { id ->
            val bunch = bunches[id] ?: return@mapNotNull null
            RecentBunchSearchItem(BunchSocialCard.from(bunch, imageUrls.profile(bunch.imageKey)), bunch.introduction)
        }
        return RecentBunchSearchList(items)
    }

    @Transactional
    fun save(userId: Long, targetBunchId: Long) {
        positive(targetBunchId)
        val currentId = lockedCurrent(userId)
        // The current bunch opens as the bunch main, not as a profile, so it is not kept (feed 6.4.2 logic 1, 5.10.1).
        if (targetBunchId == currentId) return
        if (targetBunchId !in reachable(currentId, listOf(targetBunchId))) fail(ErrorCode.BUNCH_PROFILE_UNAVAILABLE)
        recent.save(userId, currentId, targetBunchId, clock.instant().truncatedTo(ChronoUnit.MICROS))
        recent.trim(userId, currentId, MAX_RECENT)
    }

    @Transactional
    fun delete(userId: Long, targetBunchId: Long) {
        positive(targetBunchId)
        recent.delete(userId, lockedCurrent(userId), targetBunchId)
    }

    @Transactional
    fun deleteAll(userId: Long) {
        recent.deleteAll(userId, lockedCurrent(userId))
    }

    // A withdrawn member keeps no search record: the rows are personal, and a soft delete does not cascade to them.
    @Transactional
    fun removeAllOf(memberId: Long) {
        recent.deleteAllOfMember(memberId)
    }

    // Deleted, blocked and restricted bunches are not shown (feed 6.4.2 logic 6). The current bunch is the one the
    // caller has already decided, so a switch during the request cannot apply another bunch's blocks to these records.
    private fun reachable(currentId: Long, ids: List<Long>): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        return feedAccess.visibleBunchIdsForBunch(currentId, ids) - recent.findSuspendedBunchIds(ids, clock.instant())
    }

    // The member is locked so that two saves of one member cannot leave more than the limit. What is kept or removed is
    // done in the name of the current bunch, which a suspension may have reached after the interceptor (5.2.6 logic 5).
    private fun lockedCurrent(userId: Long): Long {
        members.findLockedById(userId)?.requireCompleted() ?: fail(ErrorCode.USER_NOT_FOUND)
        val currentId = access.current(userId)?.bunch?.id ?: fail(ErrorCode.CURRENT_BUNCH_REQUIRED)
        suspensions.requireNotSuspended(currentId)
        return currentId
    }

    private fun positive(id: Long) {
        if (id <= 0) fail(ErrorCode.INVALID_INPUT)
    }

    private fun fail(code: ErrorCode): Nothing = throw BusinessException(code)

    private companion object {
        const val MAX_RECENT = 10
    }
}
