package com.bunch.feed.application

import com.bunch.social.application.FeedAccessService
import com.bunch.social.application.FeedViewer
import com.bunch.global.image.ImageUrls
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.application.BundleAttributionService
import com.bunch.bundle.application.BundleLocationService
import com.bunch.feed.domain.FeedQueryRepository
import com.bunch.feed.domain.FeedSegment
import com.bunch.feed.api.dto.AdvertisementBatchResponse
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
    private val freshBundles: FeedFreshBundleService,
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

    /** What the read-only snapshot gave: the bundles of the page, before any advertisement is put between them. */
    private data class Assembled(
        val viewer: FeedViewer,
        val size: Int,
        val start: FeedCursor,
        val next: FeedCursor,
        val selected: List<Pair<Bundle, FeedSegment>>,
        val cards: Map<Long, FeedBundleCard>,
        val followingBoundary: Int?,
        val hasNext: Boolean,
        /** Just-published bundles of the current bunch not shown to the member yet; not recorded until [get]. */
        val fresh: List<Bundle> = emptyList(),
        /** The ones of [fresh] that this response really carries, once recorded; they lead [selected]. */
        val freshIds: Set<Long> = emptySet()
    )

    fun get(userId: Long, size: Int = 20, cursor: String? = null): FeedResponse {
        val read = requireNotNull(reads.execute { assemble(userId, size, cursor) })
        // Recorded apart from the read-only snapshot. A bundle a parallel request of the member recorded first
        // is left out here, so each one is shown once. They lead the page and count as bundles (6.1.5 logic 2).
        val claimed = freshBundles.claim(userId, read.fresh)
        val assembled = read.copy(
            selected = claimed.map { it to FeedSegment.PUBLIC } + read.selected,
            followingBoundary = read.followingBoundary?.plus(claimed.size),
            freshIds = claimed.map { it.id }.toSet()
        )
        val slots = (1..assembled.selected.size)
            .filter { (assembled.start.bundleCount + it) % advertisementInterval == 0L }
            .take(FeedCursor.MAX_SHOWN_ADS - assembled.start.shownAdIds.size)
        // Chosen and remembered apart from the read-only snapshot, under the member's lock, so two refreshes
        // at once neither pick the same place nor overwrite each other's record.
        val ads = advertisements.selectForFeed(
            userId = userId,
            bundleCount = assembled.selected.size,
            slots = slots,
            lastAdId = assembled.start.lastAdId,
            shownInFeed = assembled.start.shownAdIds.toSet()
        )
        return respond(assembled, ads)
    }

    private fun assemble(userId: Long, size: Int, cursor: String?): Assembled {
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

        // Only a new feed (no cursor) leads with them; the pages after it continue the list the app already holds.
        val fresh = if (cursor != null) emptyList() else {
            freshBundles.candidates(userId, viewer.currentBunchId, start.anchorTime)
        }
        val cards = cards(userId, fresh + selected.map { it.first })
        return Assembled(viewer, size, start, next, selected, cards, followingBoundary, hasNext, fresh)
    }

    private fun respond(assembled: Assembled, ads: AdvertisementBatchResponse): FeedResponse {
        val (viewer, size, start, base, selected, cards, followingBoundary, hasNext, _, freshIds) = assembled
        val adByPosition = ads.placements.associateBy { it.afterBundle }
        val items = mutableListOf<FeedItem>()
        selected.forEachIndexed { index, (bundle, segment) ->
            if (followingBoundary == index) items += FeedFollowingCaughtUpItem()
            items += FeedBundleItem(segment, cards.getValue(bundle.id), justUploaded = bundle.id in freshIds)
            adByPosition[index + 1]?.let { items += FeedAdvertisementItem(it.advertisement) }
        }
        if (followingBoundary == selected.size) items += FeedFollowingCaughtUpItem()
        val next = base.copy(
            bundleCount = start.bundleCount + selected.size,
            lastAdId = ads.lastAdId,
            shownAdIds = start.shownAdIds + ads.picks.map { it.id }
        )
        return FeedResponse(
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
