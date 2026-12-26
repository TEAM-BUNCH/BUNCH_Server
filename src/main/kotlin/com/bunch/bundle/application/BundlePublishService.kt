package com.bunch.bundle.application

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.api.dto.BundleActor
import com.bunch.bundle.api.dto.BundleProfanityState
import com.bunch.bundle.api.dto.BundleSnapshot
import com.bunch.bundle.api.dto.EditPublishedBundleRequest
import com.bunch.bundle.api.dto.PublishBundleRequest
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.domain.BundlePhoto
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.bundle.domain.BundlePublishPreparation
import com.bunch.bundle.domain.BundlePublishPreparationRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleRequestRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.domain.BundleText
import com.bunch.global.exception.ErrorCode
import com.bunch.global.profanity.ProfanityFilter
import com.bunch.image.application.ImageAssetService
import com.bunch.notification.application.NotificationWriter
import com.bunch.photo.application.PhotoService
import com.bunch.push.application.PushJobWriter
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Handles bundle publication and post-publish owner edits. */
@Service
class BundlePublishService(
    private val access: BundleAccessService,
    private val bundles: BundleRepository,
    private val photos: BundlePhotoRepository,
    private val requests: BundleRequestRepository,
    private val preparations: BundlePublishPreparationRepository,
    private val publishSnapshots: BundlePublishSnapshotService,
    private val mapper: ObjectMapper,
    private val photoService: PhotoService,
    private val locations: BundleLocationService,
    private val images: ImageAssetService,
    private val stagePolicy: BundleStagePolicy,
    private val profanity: ProfanityFilter,
    private val photoOrder: BundlePhotoOrderService,
    private val notifications: NotificationWriter,
    private val pushJobs: PushJobWriter,
    private val suspensionGuard: BunchSuspensionGuard,
    private val profanityEvaluator: BundleProfanityEvaluator,
    private val snapshots: BundleSnapshotMapper,
    private val mutations: BundleMutationSupport,
    private val clock: Clock
) {
    @Transactional
    fun validatePublish(actor: BundleActor, bunchId: Long, id: Long, key: UUID, request: PublishBundleRequest) {
        val bundle = access.lock(actor.memberId, bunchId, id)
        requirePublishPermission(actor.memberId, bundle)
        requirePublishableDraft(bundle)

        val fingerprint = publishFingerprint(request)
        val previous = preparations.findByBundleIdAndMemberIdAndRequestKey(id, actor.memberId, key)
        if (previous != null) {
            if (previous.fingerprint != fingerprint) mutations.fail(ErrorCode.IDEMPOTENCY_CONFLICT)
            if (previous.snapshot == null) mutations.fail(ErrorCode.BUNDLE_STATE_CONFLICT)
            return
        }

        val (visibility, originalIdsByPhoto) = validateDraftAndLockOriginals(bundle, request.visibility)
        val frozen = publishSnapshots.capture(bundle, visibility, originalIdsByPhoto)
        preparations.save(
            BundlePublishPreparation(
                bundleId = id,
                memberId = actor.memberId,
                requestKey = key,
                fingerprint = fingerprint,
                snapshot = mapper.valueToTree(frozen)
            )
        )
    }

    @Transactional
    fun publish(actor: BundleActor, bunchId: Long, id: Long, key: UUID, request: PublishBundleRequest): BundleSnapshot {
        val bundle = access.lock(actor.memberId, bunchId, id)
        requirePublishPermission(actor.memberId, bundle)
        val operation = "PUBLISH:$id"
        val fingerprint = publishFingerprint(request)
        mutations.replay(actor.memberId, bunchId, operation, key, fingerprint)
            ?.let { return snapshots.snapshot(it, actor.memberId) }
        val preparation = preparations.findByBundleIdAndMemberIdAndRequestKey(id, actor.memberId, key)
        if (preparation != null && preparation.fingerprint != fingerprint) {
            mutations.fail(ErrorCode.IDEMPOTENCY_CONFLICT)
        }
        if (bundle.status == BundleStatus.PUBLISHED) {
            val original = requests.findAllByBundleIdAndOperationOrderByIdAsc(id, operation).firstOrNull()
            if (preparation != null || original?.fingerprint != fingerprint ||
                preparations.findByBundleIdAndMemberIdAndRequestKey(id, original.memberId, original.requestKey) != null
            ) {
                mutations.fail(ErrorCode.BUNDLE_STATE_CONFLICT)
            }
            mutations.remember(actor.memberId, bundle, operation, key, fingerprint)
            return snapshots.snapshot(bundle, actor.memberId)
        }

        requirePublishableDraft(bundle)
        if (preparation == null) {
            if (request.visibility != Visibility.PRIVATE && preparations.existsByBundleIdAndMemberId(id, actor.memberId)) {
                mutations.fail(ErrorCode.BUNDLE_STATE_CONFLICT)
            }
            val (visibility) = validateDraftAndLockOriginals(bundle, request.visibility)
            if (bundle.visibility != visibility) {
                bundle.visibility = visibility
                bundle.visibilityVersion++
            }
        } else {
            val saved = preparation.snapshot ?: mutations.fail(ErrorCode.BUNDLE_STATE_CONFLICT)
            val frozen = mapper.treeToValue(saved, BundlePublishSnapshot::class.java)
            val originals = photoService.lockReadyPhotosForConnection(bunchId, frozen.photos.map { it.originalPhotoId })
            publishSnapshots.apply(bundle, frozen, originals)
        }
        val beforeCount = bundles.countByBunchIdAndStatus(bunchId, BundleStatus.PUBLISHED)
        val finalProfanity = profanityEvaluator.draftProfanity(bundle, profanity.current())
        if (preparation != null) {
            validateDraftContent(bundle, bundle.visibility, finalProfanity)
        } else {
            profanityEvaluator.rejectProhibitedPublish(finalProfanity)
        }
        profanityEvaluator.persistProfanity(bundle, finalProfanity)
        bundle.status = BundleStatus.PUBLISHED
        bundle.publishedAt = clock.instant()
        bundle.publishedBy = actor.memberId
        pushJobs.cancelCommentRemindersForBundle(id)
        mutations.changed(bundle, key.toString(), BundleEventType.PUBLISHED, snapshots.content(bundle, finalProfanity))
        mutations.remember(actor.memberId, bundle, operation, key, fingerprint)
        preparations.clearSnapshots(id)
        bundles.flush()
        notifications.published(
            bundle,
            actor.memberId,
            stagePolicy.stage(beforeCount + 1) > stagePolicy.stage(beforeCount)
        )
        return snapshots.snapshot(bundle, actor.memberId)
    }

    private fun requirePublishPermission(memberId: Long, bundle: Bundle) {
        if (!access.isParticipant(memberId, bundle.id) ||
            (bundle.createdBy != memberId && !access.isAdministrator(memberId, bundle.bunchId))
        ) {
            mutations.fail(ErrorCode.FORBIDDEN)
        }
    }

    private fun publishFingerprint(request: PublishBundleRequest): String =
        if (request.visibility == null) {
            // Existing publish receipts used an expectedRevision-only fingerprint when visibility was omitted.
            mutations.fingerprint(mapOf("expectedRevision" to request.expectedRevision))
        } else {
            mutations.fingerprint(request)
        }

    private fun requirePublishableDraft(bundle: Bundle) {
        if (bundle.status != BundleStatus.DRAFT) mutations.fail(ErrorCode.BUNDLE_STATE_CONFLICT)
        suspensionGuard.requireNotSuspended(bundle.bunchId)
    }

    private fun validateDraftAndLockOriginals(
        bundle: Bundle,
        requestedVisibility: Visibility?
    ): Pair<Visibility, Map<BundlePhoto, Long>> {
        val visibility = requestedVisibility ?: bundle.visibility
        validateDraftContent(bundle, visibility)
        val originalIdsByPhoto = mutations.photoRows(bundle.id).associateWith { photo ->
            photo.photoId ?: mutations.fail(ErrorCode.BUNDLE_PUBLISH_BLOCKED)
        }
        photoService.lockReadyPhotosForConnection(bundle.bunchId, originalIdsByPhoto.values)
        return requireNotNull(visibility) to originalIdsByPhoto
    }

    private fun validateDraftContent(
        bundle: Bundle,
        visibility: Visibility?,
        profanityState: BundleProfanityState = profanityEvaluator.draftProfanity(bundle, profanity.current())
    ) {
        profanityEvaluator.rejectProhibitedPublish(profanityState)
        val blockers = profanityEvaluator.publishBlockers(bundle, profanityState) +
            if (visibility == null) listOf("VISIBILITY_REQUIRED") else emptyList()
        if (blockers.isNotEmpty()) mutations.fail(ErrorCode.BUNDLE_PUBLISH_BLOCKED, mapOf("reasons" to blockers))
    }

    @Transactional
    fun editPublished(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        request: EditPublishedBundleRequest,
        requestId: String
    ): BundleSnapshot {
        val bundle = access.lock(actor.memberId, bunchId, id)
        access.requireOwner(actor.memberId, bunchId)
        mutations.mode(bundle, BundleStatus.PUBLISHED)
        mutations.version(bundle.revision, request.expectedRevision, mapOf("revision" to bundle.revision))
        val title = mutations.validateText { BundleText.title(request.title) }
        val dictionary = profanity.current()
        if (dictionary.contains(title)) {
            mutations.fail(ErrorCode.PROHIBITED_WORD, mapOf("fields" to listOf("title")))
        }
        if (title.isBlank() || request.photos.size !in 1..20 ||
            request.date?.isAfter(LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul"))) == true
        ) {
            mutations.fail(ErrorCode.INVALID_INPUT)
        }
        request.photos.forEach {
            if ((it.bundlePhotoId == null) == (it.photoId == null)) mutations.fail(ErrorCode.INVALID_INPUT)
        }
        val retainedIds = request.photos.mapNotNull { it.bundlePhotoId }
        val addedIds = request.photos.mapNotNull { it.photoId }
        mutations.validIds(retainedIds)
        mutations.validIds(addedIds)
        val current = mutations.photoRows(id)
        val byId = current.associateBy { it.id }
        if (retainedIds.any { it !in byId }) mutations.fail(ErrorCode.INVALID_INPUT)
        val sourceIds = retainedIds.mapNotNull { byId.getValue(it).photoId } + addedIds
        mutations.validIds(sourceIds)
        // Reuse a retained bundle row rather than replace its provenance through a new-photo input.
        if (addedIds.any { sourceId -> current.any { it.photoId == sourceId } }) mutations.fail(ErrorCode.INVALID_INPUT)
        val additions = if (addedIds.isEmpty()) {
            emptyMap()
        } else {
            photoService.lockReadyPhotosForConnection(bunchId, addedIds).associateBy { it.id }
        }
        val locationChange = locations.replaceLocked(bundle, request.locations)
        val removed = current.filterNot { it.id in retainedIds }
        var edited = locationChange.changed || removed.isNotEmpty() || addedIds.isNotEmpty()
        photoOrder.beforeRemoveLocked(bundle, removed)
        photos.deleteAll(removed)
        photos.flush()
        removed.forEach { images.releaseAfterCommit(it.imageAsset.id) }
        request.photos.forEachIndexed { index, input ->
            val row = input.bundlePhotoId?.let { byId.getValue(it) }
                ?: mutations.addPhoto(bundle, additions.getValue(input.photoId!!), index, actor.memberId)
            if (row.position != index) {
                row.position = index
                edited = true
            }
        }
        if (bundle.title != title) {
            bundle.title = title
            bundle.titleVersion++
            edited = true
        }
        if (bundle.date != request.date) {
            bundle.date = request.date
            bundle.dateVersion++
            edited = true
        }
        profanity.requireClean(mapOf("title" to title))
        if (edited) {
            bundle.titleHasProhibitedWord = false
            mutations.changed(bundle, requestId, BundleEventType.EDITED, snapshots.content(bundle))
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }
}
