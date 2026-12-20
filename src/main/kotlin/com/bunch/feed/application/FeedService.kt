package com.bunch.feed.application

import com.bunch.social.application.FeedAccessService
import com.bunch.global.image.ImageUrls
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.application.BundleAttributionService
import com.bunch.bundle.application.BundleLocationService
import com.bunch.feed.domain.AdvertisementPick
import com.bunch.feed.domain.FeedQueryRepository
import com.bunch.feed.domain.FeedSegment
import com.bunch.feed.api.dto.FeedAdvertisementItem
import com.bunch.feed.api.dto.FeedBunchInfo
import com.bunch.feed.api.dto.FeedBundleCard
import com.bunch.feed.api.dto.FeedBundleItem
import com.bunch.feed.api.dto.FeedCursor
import com.bunch.feed.api.dto.FeedFollowingCaughtUpItem
import com.bunch.feed.api.dto.FeedItem
import com.bunch.feed.api.dto.FeedPhoto
import com.bunch.feed.api.dto.FeedResponse
import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialLikeService
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.temporal.ChronoUnit

@Service
class FeedService(
    private val imageUrls: ImageUrls,
    private val access: FeedAccessService,
    private val query: FeedQueryRepository,
    private val cursors: FeedCursorCodec,
    private val attribution: BundleAttributionService,
    private val locations: BundleLocationService,
    private val likes: SocialLikeService,
    private val comments: SocialCommentService,
    private val advertisements: AdvertisementService,
    private val clock: Clock,
    @Value("\${bunch.feed.advertisement-interval}") private val advertisementInterval: Int,
    transactionManager: PlatformTransactionManager
) {
    private val reads = TransactionTemplate(transactionManager).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    init {
        require(advertisementInterval > 0) { "bunch.feed.advertisement-interval must be positive" }
    }

    private class Page(val response: FeedResponse, val picks: List<AdvertisementPick>)

    fun get(userId: Long, size: Int = 20, cursor: String? = null): FeedResponse {
        val page = requireNotNull(reads.execute { assemble(userId, size, cursor) })
        // Saved apart from the read-only snapshot, so two refreshes at once do not fail each other.
        if (page.picks.isNotEmpty()) advertisements.recordShown(userId, page.picks)
        return page.response
    }

    private fun assemble(userId: Long, size: Int, cursor: String?): Page {
        if (size !in 1..50) throw BusinessException(ErrorCode.INVALID_INPUT)
        val viewer = access.viewer(userId)
        val membershipContext = fingerprint(query.membershipContext(userId).map {
            "${it.id}:${it.bunchId}:${it.lastUsedAt}"
        })
        val follows = viewer.currentBunchId?.let(query::approvedFollowing).orEmpty()
        val followingContext = fingerprint(follows.map {
            "${it.id}:${it.followedBunchId}:${it.status}:${it.approvedAt}"
        })
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val start = cursor?.let { cursors.decode(it, viewer, membershipContext, followingContext, now) }
            ?: FeedCursor(
                anchorTime = now,
                segment = if (follows.isEmpty()) FeedSegment.PUBLIC else FeedSegment.FOLLOWING,
                lastTime = null,
                lastId = null,
                viewerId = userId,
                currentBunchId = viewer.currentBunchId,
                membershipContext = membershipContext,
                followingContext = followingContext
            )
        val since = start.anchorTime.minus(14, ChronoUnit.DAYS)
        // A sentinel keeps empty IN parameters portable. It can never match an identity ID.
        val followedIds = follows.map { it.followedBunchId }.ifEmpty { listOf(-1L) }
        val selected = mutableListOf<Pair<Bundle, FeedSegment>>()
        var next = start
        var followingBoundary: Int? = null
        var hasNext = false
        if (start.segment == FeedSegment.FOLLOWING) {
            val rows = query.following(
                viewer.currentBunchId, start.anchorTime, since, followedIds,
                start.lastTime, start.lastId, start.lastTime != null, PageRequest.of(0, size + 1)
            )
            val taken = rows.take(size)
            selected += taken.map { it to FeedSegment.FOLLOWING }
            if (rows.size > size) {
                hasNext = true
                next = start.copy(
                    lastTime = taken.last().publishedAt, lastId = taken.last().id, followingSeen = true
                )
            } else {
                if (start.followingSeen || taken.isNotEmpty()) followingBoundary = taken.size
                next = start.copy(
                    segment = FeedSegment.PUBLIC, lastTime = null, lastId = null,
                    followingSeen = start.followingSeen || taken.isNotEmpty()
                )
            }
        }
        if (next.segment == FeedSegment.PUBLIC) {
            val remaining = size - selected.size
            // Even at an exact section/page boundary, probe PUBLIC before deciding hasNext.
            val rows = query.publicBundles(
                viewer.currentBunchId, start.anchorTime, since, followedIds,
                next.lastTime, next.lastId, next.lastTime != null, PageRequest.of(0, remaining + 1)
            )
            val taken = rows.take(remaining)
            selected += taken.map { it to FeedSegment.PUBLIC }
            hasNext = rows.size > remaining
            if (taken.isNotEmpty()) next = next.copy(lastTime = taken.last().publishedAt, lastId = taken.last().id)
        }

        val cards = cards(userId, selected.map { it.first })
        val slots = (1..selected.size)
            .filter { (start.bundleCount + it) % advertisementInterval == 0L }
            .take(FeedCursor.MAX_SHOWN_ADS - start.shownAdIds.size)
        val ads = advertisements.selectForFeed(
            userId = userId,
            bundleCount = selected.size,
            slots = slots,
            lastAdId = start.lastAdId,
            shownInFeed = start.shownAdIds.toSet()
        )
        val adByPosition = ads.placements.associateBy { it.afterBundle }
        val items = mutableListOf<FeedItem>()
        selected.forEachIndexed { index, (bundle, segment) ->
            if (followingBoundary == index) items += FeedFollowingCaughtUpItem()
            items += FeedBundleItem(segment, cards.getValue(bundle.id))
            adByPosition[index + 1]?.let { items += FeedAdvertisementItem(it.advertisement) }
        }
        if (followingBoundary == selected.size) items += FeedFollowingCaughtUpItem()
        next = next.copy(
            bundleCount = start.bundleCount + selected.size,
            lastAdId = ads.lastAdId,
            shownAdIds = start.shownAdIds + ads.picks.map { it.id }
        )
        val response = FeedResponse(
            anchorTime = start.anchorTime,
            currentBunchId = viewer.currentBunchId,
            canInteract = viewer.currentBunchId != null,
            size = size,
            bundleCount = selected.size,
            items = items,
            nextCursor = if (hasNext) cursors.encode(next) else null,
            hasNext = hasNext,
            endReached = !hasNext
        )
        return Page(response, ads.picks)
    }

    private fun cards(userId: Long, bundles: List<Bundle>): Map<Long, FeedBundleCard> {
        if (bundles.isEmpty()) return emptyMap()
        val ids = bundles.map { it.id }
        val photos = query.photos(ids).groupBy { it.bundleId }
        val bunches = query.bunches(bundles.map { it.bunchId }.distinct()).associateBy { it.id }
        val people = attribution.publishedAll(bundles)
        val places = locations.listForBundles(ids)
        val likeCounts = likes.summaries(userId, ids)
        val commentCounts = comments.counts(userId, ids)
        return bundles.associate { bundle ->
            val profile = bunches.getValue(bundle.bunchId)
            val images = photos[bundle.id].orEmpty().map {
                FeedPhoto(it.id, imageUrls.thumbnail(it.imageAsset.objectKey), it.position)
            }
            val reactions = likeCounts.getValue(bundle.id)
            bundle.id to FeedBundleCard(
                id = bundle.id,
                bunch = FeedBunchInfo(
                    profile.id, profile.name, imageUrls.profile(profile.imageKey), profile.characterType, profile.visibility
                ),
                publishedAt = requireNotNull(bundle.publishedAt),
                title = bundle.title,
                date = bundle.date,
                coverImageUrl = images.firstOrNull()?.imageUrl,
                photos = images,
                locations = places.getValue(bundle.id),
                participants = people.getValue(bundle.id).participants,
                likeCount = reactions.likeCount,
                likedByCurrentBunch = reactions.likedByCurrentBunch,
                commentCount = commentCounts.getValue(bundle.id)
            )
        }
    }

    private fun fingerprint(values: List<String>): String = Sha256.joined("\n", values)
}
