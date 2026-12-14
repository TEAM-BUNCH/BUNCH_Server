package com.bunch.bundle.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bundle.api.dto.BundleCommentEventData
import com.bunch.bundle.api.dto.BundlePhotoResponse
import com.bunch.bundle.api.dto.BundleProfanityState
import com.bunch.bundle.api.dto.BundleSnapshot
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleComment
import com.bunch.bundle.domain.BundlePhoto
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.domain.BundleText
import com.bunch.global.image.ImageUrls
import com.bunch.photo.domain.PhotoRepository
import com.bunch.social.api.dto.SocialLikeSummary
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialLikeService
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

/** Assembles bundle snapshots, realtime delta payloads, and recommended date chips. */
@Component
class BundleSnapshotMapper(
    private val imageUrls: ImageUrls,
    private val access: BundleAccessService,
    private val attribution: BundleAttributionService,
    private val picks: BundlePhotoPickService,
    private val likes: SocialLikeService,
    private val socialComments: SocialCommentService,
    private val locations: BundleLocationService,
    private val originalPhotos: PhotoRepository,
    private val photos: BundlePhotoRepository,
    private val memberships: BunchMembershipRepository,
    private val titleCrdt: TitleCrdtService,
    private val profanityEvaluator: BundleProfanityEvaluator,
    private val clock: Clock
) {
    fun snapshot(
        bundle: Bundle,
        userId: Long,
        likeSummary: SocialLikeSummary? = null,
        commentTotal: Long? = null,
        thumbnails: Boolean = false
    ): BundleSnapshot {
        val draft = bundle.status == BundleStatus.DRAFT
        val profanityState = profanityEvaluator.eventProfanity(bundle)
        if (draft && bundle.titleCrdt == null) bundle.titleCrdt = titleCrdt.initialState(bundle.title)
        val people = if (draft) attribution.draft(bundle) else attribution.published(bundle)
        val photoPicks = picks.summaries(bundle, userId, people.participants)
        val social = if (draft) {
            SocialLikeSummary()
        } else {
            likeSummary ?: likes.summaries(userId, listOf(bundle.id))[bundle.id] ?: SocialLikeSummary()
        }
        val count = if (draft) 0 else commentTotal ?: socialComments.counts(userId, listOf(bundle.id))[bundle.id] ?: 0
        return BundleSnapshot(
            bundle.id,
            bundle.bunchId,
            bundle.createdBy,
            bundle.status,
            bundle.title,
            bundle.titleVersion,
            bundle.visibility,
            bundle.visibilityVersion,
            bundle.date,
            bundle.dateVersion,
            bundle.revision,
            photos.findAllByBundleIdOrderByPositionAscIdAsc(bundle.id).map {
                photoResponse(it, thumbnails).copy(picks = photoPicks.getValue(it.id))
            },
            people.participants,
            people.comments,
            dateChips(bundle),
            if (draft) profanityEvaluator.publishBlockers(bundle, requireNotNull(profanityState)) else emptyList(),
            access.permissions(userId, bundle),
            bundle.createdAt,
            bundle.updatedAt,
            bundle.publishedAt,
            bundle.locationVersion,
            locations.listForBundles(listOf(bundle.id)).getValue(bundle.id),
            social.likeCount,
            social.likedByCurrentBunch,
            count,
            bundle.publishedBy,
            publisherNickname(bundle),
            if (draft) bundle.titleCrdt ?: titleCrdt.initialState(bundle.title) else null,
            BundleText.titleTooLong(bundle.title),
            profanity = profanityState
        )
    }

    fun content(
        bundle: Bundle,
        profanityState: BundleProfanityState? = profanityEvaluator.eventProfanity(bundle)
    ): Map<String, Any?> = mapOf(
        "status" to bundle.status,
        "title" to bundle.title,
        "titleVersion" to bundle.titleVersion,
        "visibility" to bundle.visibility,
        "visibilityVersion" to bundle.visibilityVersion,
        "date" to bundle.date,
        "dateVersion" to bundle.dateVersion,
        "publishedAt" to bundle.publishedAt,
        "publishedBy" to bundle.publishedBy,
        "publisherNickname" to publisherNickname(bundle),
        "locationVersion" to bundle.locationVersion,
        "locations" to locations.listForBundles(listOf(bundle.id)).getValue(bundle.id)
    ) + titleChanges(bundle, profanityState) + photoChanges(bundle) + participantChanges(bundle, profanityState)

    fun titleChanges(
        bundle: Bundle,
        profanityState: BundleProfanityState? = profanityEvaluator.eventProfanity(bundle)
    ): Map<String, Any?> = mapOf(
        "value" to bundle.title,
        "version" to bundle.titleVersion,
        "title" to bundle.title,
        "titleVersion" to bundle.titleVersion,
        "titleCrdtState" to if (bundle.status == BundleStatus.DRAFT) {
            bundle.titleCrdt ?: titleCrdt.initialState(bundle.title)
        } else {
            null
        },
        "titleTooLong" to BundleText.titleTooLong(bundle.title),
        "profanity" to profanityState,
        "publishBlockers" to if (bundle.status == BundleStatus.DRAFT && profanityState != null) {
            profanityEvaluator.publishBlockers(bundle, profanityState)
        } else {
            emptyList<String>()
        }
    )

    fun photoChanges(bundle: Bundle): Map<String, Any?> = mapOf(
        "photos" to photos.findAllByBundleIdOrderByPositionAscIdAsc(bundle.id).map { photoResponse(it) },
        "dateChips" to dateChips(bundle)
    )

    fun participantChanges(
        bundle: Bundle,
        profanityState: BundleProfanityState? = profanityEvaluator.eventProfanity(bundle)
    ): Map<String, Any?> {
        val people = if (bundle.status == BundleStatus.PUBLISHED) {
            attribution.published(bundle)
        } else {
            attribution.draft(bundle)
        }
        return mapOf(
            "participants" to people.participants,
            "comments" to people.comments,
            "profanity" to profanityState,
            "publishBlockers" to if (bundle.status == BundleStatus.DRAFT && profanityState != null) {
                profanityEvaluator.publishBlockers(bundle, profanityState)
            } else {
                emptyList<String>()
            }
        )
    }

    fun commentEvent(bundle: Bundle, row: BundleComment, state: BundleProfanityState) = BundleCommentEventData(
        memberId = row.memberId,
        content = row.content,
        version = row.version,
        createdAt = row.createdAt,
        updatedAt = row.updatedAt,
        id = row.id,
        profanity = state,
        publishBlockers = profanityEvaluator.publishBlockers(bundle, state)
    )

    // The day of the recommended bundle the draft was made from comes first (4.3.11), then the days of the photos with
    // the most photos first. There are three chips at most.
    fun dateChips(bundle: Bundle): List<LocalDate> {
        if (bundle.date != null) return emptyList()
        val today = LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul"))
        val recommended = bundle.recommendedDate?.takeUnless { it.isAfter(today) }
        val ids = photos.findAllByBundleIdOrderByPositionAscIdAsc(bundle.id).mapNotNull { it.photoId }
        val photoDays = if (ids.isEmpty()) {
            emptyList()
        } else {
            originalPhotos.findAllByIdInOrderByIdAsc(ids).mapNotNull { it.capturedDate }
                .filterNot { it.isAfter(today) }.groupingBy { it }.eachCount().entries
                .sortedWith(compareByDescending<Map.Entry<LocalDate, Int>> { it.value }.thenBy { it.key })
                .map { it.key }
        }
        return (listOfNotNull(recommended) + photoDays.filterNot { it == recommended }).take(3)
    }

    private fun publisherNickname(bundle: Bundle): String? = bundle.publishedBy?.let { memberId ->
        memberships.findByMemberIdAndBunchIdAndStatus(memberId, bundle.bunchId)?.member?.nickname ?: "작성자"
    }

    private fun photoResponse(row: BundlePhoto, thumbnail: Boolean = false) = BundlePhotoResponse(
        row.id,
        row.photoId,
        row.imageAsset.id,
        if (thumbnail) imageUrls.thumbnail(row.imageAsset.objectKey) else imageUrls.full(row.imageAsset.objectKey),
        row.position,
        row.addedBy,
        row.addedAt
    )
}
