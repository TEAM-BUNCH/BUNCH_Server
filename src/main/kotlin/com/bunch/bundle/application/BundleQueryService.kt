package com.bunch.bundle.application

import com.bunch.bundle.api.dto.BundlePage
import com.bunch.bundle.api.dto.BundleSnapshot
import com.bunch.bundle.api.dto.BundleSummary
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.social.api.dto.SocialLikeSummary
import com.bunch.social.application.FeedAccessService
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialLikeService
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Bundle read operations: single snapshot, paginated list, and bunch bundle summary. */
@Service
class BundleQueryService(
    private val access: BundleAccessService,
    private val feedAccess: FeedAccessService,
    private val bundles: BundleRepository,
    private val likes: SocialLikeService,
    private val socialComments: SocialCommentService,
    private val stagePolicy: BundleStagePolicy,
    private val snapshots: BundleSnapshotMapper
) {
    @Transactional
    fun get(userId: Long, bunchId: Long, bundleId: Long): BundleSnapshot =
        snapshots.snapshot(access.lock(userId, bunchId, bundleId), userId)

    @Transactional
    fun list(userId: Long, bunchId: Long, status: BundleStatus, page: Int, size: Int): BundlePage {
        access.lockBunch(userId, bunchId)
        if (page < 0 || size !in 1..50) throw BusinessException(ErrorCode.INVALID_INPUT)
        val sort = Sort.by(Sort.Direction.DESC, if (status == BundleStatus.DRAFT) "updatedAt" else "publishedAt", "id")
        val pageable = PageRequest.of(page, size, sort)
        val result = if (status == BundleStatus.PUBLISHED) {
            feedAccess.publishedBundles(userId, bunchId, pageable)
        } else {
            bundles.findAllByBunchIdAndStatus(bunchId, status, pageable)
        }
        val ids = result.content.filter { it.status == BundleStatus.PUBLISHED }.map { it.id }
        val likeTotals = likes.summaries(userId, ids)
        val commentTotals = socialComments.counts(userId, ids)
        return BundlePage(
            result.content.map {
                snapshots.snapshot(
                    it,
                    userId,
                    likeTotals[it.id] ?: SocialLikeSummary(),
                    commentTotals[it.id] ?: 0,
                    thumbnails = true
                )
            },
            page,
            size,
            result.totalElements
        )
    }

    @Transactional(readOnly = true)
    fun summary(userId: Long, bunchId: Long): BundleSummary {
        access.requireMember(userId, bunchId)
        val published = bundles.countByBunchIdAndStatus(bunchId, BundleStatus.PUBLISHED)
        return BundleSummary(
            bundles.countByBunchIdAndStatus(bunchId, BundleStatus.DRAFT),
            published,
            stagePolicy.stage(published)
        )
    }
}
