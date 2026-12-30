package com.bunch.feed.application

import com.bunch.social.application.FeedAccessService
import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.bunch.domain.BunchRepository
import com.bunch.feed.domain.Advertisement
import com.bunch.feed.domain.SpotRepository
import com.bunch.feed.api.dto.AdvertisementDetailResponse
import org.springframework.transaction.annotation.Isolation
import com.bunch.feed.domain.AdvertisementPick
import com.bunch.feed.domain.AdvertisementRepository
import com.bunch.feed.domain.PlaceKey
import com.bunch.feed.domain.ViewedPlaceRow
import com.bunch.feed.api.dto.AdvertisementBatchResponse
import com.bunch.feed.api.dto.AdvertisementLikeResponse
import com.bunch.feed.api.dto.AdvertisementPlacement
import com.bunch.feed.api.dto.AdvertisementResponse
import com.bunch.feed.api.dto.FeedCursor
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.member.domain.MemberRepository
import com.bunch.kok.api.dto.KokResponse
import com.bunch.kok.application.KokService
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

@Service
class AdvertisementService(
    private val advertisements: AdvertisementRepository,
    private val spots: SpotRepository,
    private val access: FeedAccessService,
    private val members: MemberRepository,
    private val bunches: BunchRepository,
    private val suspensions: BunchSuspensionGuard,
    private val entityManager: EntityManager,
    private val selector: AdvertisementSelector,
    private val pins: KokService,
    private val imageUrls: ImageUrls,
    private val clock: Clock
) {
    /**
     * Chooses the advertisements for one page and remembers the places as shown, in one transaction under the
     * member's lock. Two refreshes of one member at once therefore queue: the second reads what the first wrote,
     * so neither picks the same last place nor erases the other's round (feed 6.1.5).
     * A place counts as shown once it is put in a feed response, whether or not it is scrolled to.
     */
    @Transactional
    fun selectForFeed(
        userId: Long,
        bundleCount: Int,
        slots: List<Int>,
        lastAdId: Long?,
        shownInFeed: Set<Long> = emptySet()
    ): AdvertisementBatchResponse {
        if (bundleCount !in 0..FeedCursor.MAX_BUNDLES_PER_RESPONSE || slots.any { it !in 1..bundleCount } ||
            slots.zipWithNext().any { (left, right) -> left >= right } ||
            (lastAdId != null && lastAdId <= 0)
        ) fail(ErrorCode.INVALID_INPUT)
        val viewer = access.viewer(userId)
        if (bundleCount == 0 || slots.isEmpty()) return AdvertisementBatchResponse(emptyList(), lastAdId)
        // Read first only to skip the lock when there is nothing to show. What was shown is read after it.
        val candidates = advertisements.findEligible(userId, clock.instant()).associateBy { it.id }
        if (candidates.isEmpty()) return AdvertisementBatchResponse(emptyList(), lastAdId)
        members.findLockedById(userId) ?: fail(ErrorCode.USER_NOT_FOUND)
        val candidatePlaces = candidates.mapValues { (_, row) -> placeOf(row) }
        val known = candidatePlaces + placesOfOthers(shownInFeed + listOfNotNull(lastAdId) - candidates.keys)
        // A new feed has no previous place of its own, so the one shown last time counts. It does too when the
        // cursor's last advertisement was deleted since, because nothing is known of its place any more.
        val previous = lastAdId?.let(known::get) ?: advertisements.findLastViewed(userId)?.let(::placeOf)
        val seen = advertisements.findSeenInCycle(userId).map(::placeOf).toSet()
        val selected = selector.select(
            candidates = candidatePlaces,
            slots = slots.size,
            previous = previous,
            shownInFeed = shownInFeed.mapNotNull(known::get).toSet(),
            seenInCycle = seen
        )
        val picks = selected.filterNotNull()
        recordShown(userId, picks)
        val cards = responses(picks.map { candidates.getValue(it.id) }, viewer.currentBunchId)
        val placements = slots.zip(selected).mapNotNull { (afterBundle, pick) ->
            pick?.let { AdvertisementPlacement(afterBundle, cards.getValue(it.id)) }
        }
        return AdvertisementBatchResponse(placements, picks.lastOrNull()?.id ?: lastAdId, picks)
    }

    private fun recordShown(userId: Long, picks: List<AdvertisementPick>) {
        picks.forEach {
            if (it.startsCycle) advertisements.startNewCycle(userId)
            advertisements.markViewed(userId, it.place.provider, it.place.externalId)
        }
    }

    // The cursor remembers advertisements by id. One hidden or over by now still has its place; one deleted has
    // none, and is left out: it can no longer be shown, and its place is judged by the advertisements still there.
    private fun placesOfOthers(ids: Set<Long>): Map<Long, PlaceKey> =
        if (ids.isEmpty()) emptyMap() else advertisements.findAllById(ids).associate { it.id to placeOf(it) }

    private fun placeOf(row: Advertisement) = PlaceKey(row.placeProvider, row.placeExternalId)

    private fun placeOf(row: ViewedPlaceRow) = PlaceKey(row.provider, row.externalId)

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun read(userId: Long, advertisementId: Long): AdvertisementDetailResponse {
        positive(advertisementId)
        val viewer = access.viewer(userId)
        val advertisement = advertisements.findById(advertisementId)
            .orElseThrow { BusinessException(ErrorCode.RESOURCE_NOT_FOUND) }
        requireVisible(userId, advertisement)
        val card = responses(listOf(advertisement), viewer.currentBunchId).getValue(advertisementId)
        val extra = spots.extraPhotos(advertisementId).map { it.objectKey?.let(imageUrls::full) ?: requireNotNull(it.url) }
        return AdvertisementDetailResponse(card, listOf(card.photoUrl) + extra, advertisement.description)
    }

    /** The card of an advertisement was shown to the member (admin specification 9.4.13). Each call counts. */
    @Transactional
    fun recordImpression(userId: Long, advertisementId: Long) {
        shownTo(userId, advertisementId)
        advertisements.countImpression(advertisementId)
    }

    /** The photo was pressed to open the link (feed 6.1.5). Without a link nothing happens, so nothing counts. */
    @Transactional
    fun recordClick(userId: Long, advertisementId: Long) {
        if (shownTo(userId, advertisementId).externalLink == null) return
        advertisements.countClick(advertisementId)
    }

    @Transactional
    fun pin(userId: Long, advertisementId: Long): KokResponse {
        positive(advertisementId)
        // G reenters the member and bunch locks.
        lockActingBunch(userId)
        val advertisement = locked(advertisementId)
        requireVisible(userId, advertisement)
        return pins.pinAdvertisement(userId, advertisement.id, advertisement.place())
    }

    /** A bunch likes an advertisement once, whoever of its members presses (feed 6.1.5). */
    @Transactional
    fun like(userId: Long, advertisementId: Long): AdvertisementLikeResponse {
        val bunchId = actingBunchFor(userId, advertisementId)
        advertisements.like(bunchId, advertisementId)
        return likeResponse(bunchId, advertisementId)
    }

    @Transactional
    fun unlike(userId: Long, advertisementId: Long): AdvertisementLikeResponse {
        val bunchId = actingBunchFor(userId, advertisementId)
        advertisements.unlike(bunchId, advertisementId)
        return likeResponse(bunchId, advertisementId)
    }

    @Transactional
    fun hide(userId: Long, advertisementId: Long) {
        positive(advertisementId)
        lockMember(userId)
        locked(advertisementId)
        // Hiding stays personal; the bunch the member is looking at is kept to count bunches (admin 9.4.4).
        advertisements.hide(userId, advertisementId, access.viewer(userId).currentBunchId)
    }

    private fun shownTo(userId: Long, advertisementId: Long): Advertisement {
        positive(advertisementId)
        access.viewer(userId)
        val advertisement = advertisements.findById(advertisementId)
            .orElseThrow { BusinessException(ErrorCode.RESOURCE_NOT_FOUND) }
        requireVisible(userId, advertisement)
        return advertisement
    }

    private fun responses(rows: List<Advertisement>, currentBunchId: Long?): Map<Long, AdvertisementResponse> {
        if (rows.isEmpty()) return emptyMap()
        val places = rows.associate { it.id to it.place() }
        val existing = currentBunchId?.let { bunchId ->
            pins.findForPlaces(bunchId, places.values.distinctBy { it.provider to it.externalId })
                .associateBy { it.provider to it.externalId }
        }.orEmpty()
        val likes = likesOf(currentBunchId, places.keys)
        return rows.associate { row ->
            val place = places.getValue(row.id)
            val pinId = existing[place.provider to place.externalId]?.id
            row.id to AdvertisementResponse(
                id = row.id,
                name = row.name,
                introduction = row.introduction,
                locationGuide = row.locationGuide,
                photoUrl = photoUrl(row),
                tags = row.tags,
                externalLink = row.externalLink,
                place = place,
                pinned = pinId != null,
                pinId = pinId,
                canPin = currentBunchId != null,
                likeCount = likes[row.id]?.likeCount ?: 0,
                likedByCurrentBunch = likes[row.id]?.likedByCurrentBunch ?: false
            )
        }
    }

    private fun likesOf(currentBunchId: Long?, advertisementIds: Collection<Long>) =
        advertisements.countLikes(currentBunchId, advertisementIds).associateBy { it.advertisementId }

    private fun likeResponse(bunchId: Long, advertisementId: Long): AdvertisementLikeResponse {
        val likes = likesOf(bunchId, listOf(advertisementId))[advertisementId]
        return AdvertisementLikeResponse(
            advertisementId = advertisementId,
            likeCount = likes?.likeCount ?: 0,
            likedByCurrentBunch = likes?.likedByCurrentBunch ?: false
        )
    }

    private fun actingBunchFor(userId: Long, advertisementId: Long): Long {
        positive(advertisementId)
        val bunchId = lockActingBunch(userId)
        requireVisible(userId, locked(advertisementId))
        return bunchId
    }

    // Lock in member -> current bunch -> advertisement order. The interceptor looks at the bunch before the handler
    // runs, so the bunch locked here is checked again: a switch in between may land on a suspended bunch (5.2.6).
    private fun lockActingBunch(userId: Long): Long {
        lockMember(userId)
        val actorBunchId = access.requireActor(userId).bunch.id
        val bunch = bunches.findLocked(actorBunchId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        entityManager.refresh(bunch)
        if (access.requireActor(userId).bunch.id != actorBunchId) fail(ErrorCode.FORBIDDEN)
        suspensions.requireNotSuspended(actorBunchId)
        return actorBunchId
    }

    private fun photoUrl(advertisement: Advertisement): String =
        advertisement.photoAsset?.let { imageUrls.full(it.objectKey) } ?: requireNotNull(advertisement.photoUrl)

    private fun requireVisible(userId: Long, advertisement: Advertisement) {
        if (!advertisement.shownAt(clock.instant()) || advertisements.isHidden(userId, advertisement.id)) {
            fail(ErrorCode.RESOURCE_NOT_FOUND)
        }
    }

    private fun lockMember(userId: Long) {
        val member = members.findLockedById(userId) ?: fail(ErrorCode.USER_NOT_FOUND)
        entityManager.refresh(member)
        member.requireCompleted()
    }

    private fun locked(advertisementId: Long): Advertisement {
        val advertisement = advertisements.findLocked(advertisementId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        entityManager.refresh(advertisement)
        return advertisement
    }

    private fun positive(id: Long) {
        if (id <= 0) fail(ErrorCode.INVALID_INPUT)
    }

    private fun fail(code: ErrorCode): Nothing = throw BusinessException(code)
}
