package com.bunch.bunch.application

import com.bunch.social.application.BunchSocialAccessService
import com.bunch.global.image.ImageUrls
import com.bunch.bunch.domain.PublicBundlePhotoRow
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchPublicRepository
import com.bunch.bunch.api.dto.BunchPublicBundleCard
import com.bunch.bunch.api.dto.BunchPublicBundleComment
import com.bunch.bunch.api.dto.BunchPublicBundleContributor
import com.bunch.bunch.api.dto.BunchPublicBundleDetail
import com.bunch.bunch.api.dto.BunchPublicBundlePhoto
import com.bunch.bunch.api.dto.BunchMemberResponse
import com.bunch.social.api.dto.BunchSocialPage
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.api.dto.BundleLocationResponse
import com.bunch.bundle.application.BundlePhotoPickService
import com.bunch.bundle.application.BundleAccessService
import com.bunch.bundle.application.BundleAttributionService
import com.bunch.bundle.application.BundleLocationService
import com.bunch.social.application.FeedAccessService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.social.api.dto.SocialLikeSummary
import com.bunch.social.application.SocialLikeService
import com.bunch.social.application.SocialCommentService
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
class BunchPublicService(
    private val imageUrls: ImageUrls,
    private val access: BunchSocialAccessService,
    private val feedAccess: FeedAccessService,
    private val publicRepository: BunchPublicRepository,
    private val memberships: BunchMembershipRepository,
    private val bundleAccess: BundleAccessService,
    private val attribution: BundleAttributionService,
    private val picks: BundlePhotoPickService,
    private val locations: BundleLocationService,
    private val likes: SocialLikeService,
    private val socialComments: SocialCommentService
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun members(userId: Long, targetId: Long): List<BunchMemberResponse> {
        val target = access.target(userId, targetId, requireContent = true)
        return memberships.findActiveMembers(target.id).map { BunchMemberResponse.from(it, imageUrls.profile(it.member.imageKey)) }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun bundles(
        userId: Long,
        targetId: Long,
        page: Int,
        size: Int
    ): BunchSocialPage<BunchPublicBundleCard> {
        val pageable = pageable(page, size)
        val result = feedAccess.publishedBundles(userId, targetId, pageable)
        val coverImageUrls = if (result.content.isEmpty()) {
            emptyMap()
        } else {
            publicRepository.findFirstCoverImages(result.content.map { it.id })
                .associate { it.bundleId to imageUrls.thumbnail(it.objectKey) }
        }
        val ids = result.content.map { it.id }
        val places = locations.listForBundles(ids)
        val likeTotals = likes.summaries(userId, ids)
        val commentTotals = socialComments.counts(userId, ids)
        val items = result.content.map { bundle ->
            bundleCard(
                bundle, coverImageUrls[bundle.id], places.getValue(bundle.id),
                likeTotals[bundle.id] ?: SocialLikeSummary(), commentTotals[bundle.id] ?: 0
            )
        }
        return BunchSocialPage(
            items = items,
            page = page,
            size = size,
            totalElements = result.totalElements,
            hasNext = result.hasNext()
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun bundle(
        userId: Long,
        targetId: Long,
        bundleId: Long
    ): BunchPublicBundleDetail {
        positive(bundleId)
        val target = access.target(userId, targetId, requireContent = true)
        val bundle = feedAccess.readPublishedBundle(userId, bundleId)
        if (bundle.bunchId != target.id) throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
        val photos = publicRepository.findBundlePhotos(bundle.id)
        return bundleDetail(userId, bundle, photos)
    }

    private fun bundleCard(
        bundle: Bundle,
        coverImageUrl: String?,
        places: List<BundleLocationResponse>,
        social: SocialLikeSummary,
        commentCount: Long
    ): BunchPublicBundleCard {
        return BunchPublicBundleCard(
            id = bundle.id,
            bunchId = bundle.bunchId,
            title = bundle.title,
            coverImageUrl = coverImageUrl,
            date = bundle.date,
            publishedAt = bundle.publishedAt,
            locations = places,
            likeCount = social.likeCount,
            likedByCurrentBunch = social.likedByCurrentBunch,
            commentCount = commentCount,
            visibility = bundle.visibility
        )
    }

    private fun bundleDetail(
        userId: Long,
        bundle: Bundle,
        photoRows: List<PublicBundlePhotoRow>
    ): BunchPublicBundleDetail {
        val people = attribution.published(bundle)
        val photoPicks = picks.summaries(bundle, userId, people.participants)
        val social = likes.summaries(userId, listOf(bundle.id))[bundle.id] ?: SocialLikeSummary()
        return BunchPublicBundleDetail(
            id = bundle.id,
            bunchId = bundle.bunchId,
            title = bundle.title,
            coverImageUrl = photoRows.firstOrNull()?.let { imageUrls.thumbnail(it.objectKey) },
            date = bundle.date,
            publishedAt = bundle.publishedAt,
            photos = photoRows.map {
                BunchPublicBundlePhoto(it.id, imageUrls.full(it.objectKey), it.position, photoPicks.getValue(it.id))
            },
            contributors = people.participants.map {
                BunchPublicBundleContributor(it.memberId, it.nickname, it.imageUrl, it.profileAvailable)
            },
            comments = people.comments.map {
                BunchPublicBundleComment(
                    it.id, it.memberId, it.nickname, it.imageUrl, it.content, it.updatedAt, it.profileAvailable
                )
            },
            locations = locations.listForBundles(listOf(bundle.id)).getValue(bundle.id),
            revision = bundle.revision,
            visibility = bundle.visibility,
            permissions = bundleAccess.permissions(userId, bundle),
            likeCount = social.likeCount,
            likedByCurrentBunch = social.likedByCurrentBunch,
            commentCount = socialComments.counts(userId, listOf(bundle.id))[bundle.id] ?: 0
        )
    }

    private fun pageable(page: Int, size: Int): PageRequest {
        if (page < 0 || size !in 1..50 || page.toLong() * size > Int.MAX_VALUE) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        return PageRequest.of(page, size, Sort.unsorted())
    }

    private fun positive(id: Long) {
        if (id <= 0) throw BusinessException(ErrorCode.INVALID_INPUT)
    }
}
