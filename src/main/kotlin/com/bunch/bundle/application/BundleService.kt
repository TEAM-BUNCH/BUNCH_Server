package com.bunch.bundle.application

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bunch.domain.MembershipStatus
import com.bunch.bundle.api.dto.BundleActor
import com.bunch.bundle.api.dto.BundleChangedEvent
import com.bunch.bundle.api.dto.BundleDateRequest
import com.bunch.bundle.api.dto.BundlePage
import com.bunch.bundle.api.dto.BundlePhotoChangeResult
import com.bunch.bundle.api.dto.BundlePhotoChangesRequest
import com.bunch.bundle.api.dto.BundleSnapshot
import com.bunch.bundle.api.dto.BundleSummary
import com.bunch.bundle.api.dto.BundleTextRequest
import com.bunch.bundle.api.dto.BundleTitleState
import com.bunch.bundle.api.dto.BundleVisibilityRequest
import com.bunch.bundle.api.dto.CreateBundleRequest
import com.bunch.bundle.api.dto.EditPublishedBundleRequest
import com.bunch.bundle.api.dto.MoveBundlePhotoRequest
import com.bunch.bundle.api.dto.PublishBundleRequest
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleComment
import com.bunch.bundle.domain.BundleCommentRepository
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.domain.BundleParticipant
import com.bunch.bundle.domain.BundleParticipantRepository
import com.bunch.bundle.domain.BundlePhotoCapacityMode
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.bundle.domain.BundlePublishPreparationRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.domain.BundleText
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.profanity.ProfanityFilter
import com.bunch.image.application.ImageAssetService
import com.bunch.notification.application.NotificationWriter
import com.bunch.photo.application.PhotoService
import com.bunch.photo.domain.PhotoRepository
import com.bunch.photo.domain.ProcessingStatus
import com.bunch.push.application.PushJobWriter
import com.bunch.recommendation.application.RecommendationService
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Draft lifecycle, collaborative editing, moderation, and cleanup facade for bundles. */
@Service
class BundleService(
    private val access: BundleAccessService,
    private val bunches: BunchRepository,
    private val bundles: BundleRepository,
    private val photos: BundlePhotoRepository,
    private val participants: BundleParticipantRepository,
    private val comments: BundleCommentRepository,
    private val memberships: BunchMembershipRepository,
    private val photoService: PhotoService,
    private val originalPhotos: PhotoRepository,
    private val images: ImageAssetService,
    private val events: ApplicationEventPublisher,
    private val titleCrdt: TitleCrdtService,
    private val profanity: ProfanityFilter,
    private val photoOrder: BundlePhotoOrderService,
    private val recommendations: RecommendationService,
    private val notifications: NotificationWriter,
    private val pushJobs: PushJobWriter,
    private val suspensionGuard: BunchSuspensionGuard,
    private val queryService: BundleQueryService,
    private val publishService: BundlePublishService,
    private val publishPreparations: BundlePublishPreparationRepository,
    private val profanityEvaluator: BundleProfanityEvaluator,
    private val snapshots: BundleSnapshotMapper,
    private val mutations: BundleMutationSupport,
    private val clock: Clock
) {
    @Transactional
    fun create(actor: BundleActor, bunchId: Long, key: UUID, request: CreateBundleRequest): BundleSnapshot {
        access.lockBunch(actor.memberId, bunchId)
        val fingerprint = mutations.fingerprint(request)
        mutations.replay(actor.memberId, bunchId, "CREATE", key, fingerprint)
            ?.let { return snapshots.snapshot(it, actor.memberId) }
        // A suspended bunch makes no bundle (admin specification 9.3.12).
        suspensionGuard.requireNotSuspended(bunchId)
        if (memberships.countByBunchIdAndStatus(bunchId) < 2) mutations.fail(ErrorCode.BUNDLE_LIMIT_EXCEEDED)
        if (bundles.countByBunchIdAndStatus(bunchId, BundleStatus.DRAFT) >= 10) {
            mutations.fail(ErrorCode.BUNDLE_LIMIT_EXCEEDED)
        }
        if (request.photoIds.size !in 1..20) mutations.fail(ErrorCode.INVALID_INPUT)
        mutations.validIds(request.photoIds)
        mutations.validIds(request.participantMemberIds)
        if (request.participantMemberIds.isEmpty() || actor.memberId in request.participantMemberIds) {
            mutations.fail(ErrorCode.INVALID_INPUT)
        }
        // The query applies membership, account and signup status in the database after the bunch lock.
        val currentMembers = memberships.findActiveProfilesForBunches(listOf(bunchId)).map { it.member.id }.toSet()
        val selectedParticipantIds = request.participantMemberIds.filter { memberId ->
            when {
                memberId in currentMembers -> true
                memberships.existsByMemberIdAndBunchIdAndStatus(memberId, bunchId) -> mutations.fail(ErrorCode.FORBIDDEN)
                memberships.existsByMemberIdAndBunchIdAndStatus(memberId, bunchId, MembershipStatus.LEFT) ||
                    memberships.existsByMemberIdAndBunchIdAndStatus(
                        memberId,
                        bunchId,
                        MembershipStatus.REMOVED
                    ) -> false
                else -> mutations.fail(ErrorCode.FORBIDDEN)
            }
        }
        val found = originalPhotos.findAllLockedByIdInOrderByIdAsc(request.photoIds)
        if (found.any { it.bunch.id != bunchId || it.processingStatus != ProcessingStatus.READY }) {
            mutations.fail(ErrorCode.INVALID_INPUT)
        }
        val foundIds = found.map { it.id }.toSet()
        val missingIds = request.photoIds.filter { it !in foundIds }
        if (missingIds.isNotEmpty()) {
            mutations.fail(ErrorCode.PHOTO_SELECTION_CHANGED, mapOf("missingPhotoIds" to missingIds))
        }
        val selected = photoService.lockReadyPhotosForConnection(bunchId, request.photoIds)
        val recommended = request.recommendationId?.let { recommendations.useCandidate(bunchId, it) }
        val dictionary = profanity.current()
        val bundle = bundles.saveAndFlush(
            Bundle(
                bunchId = bunchId,
                createdBy = actor.memberId,
                title = recommended?.title.orEmpty(),
                recommendedDate = recommended?.startDate,
                createdAt = clock.instant()
            )
        )
        bundle.titleCrdt = titleCrdt.initialState(bundle.title)
        selected.forEachIndexed { index, photo -> mutations.addPhoto(bundle, photo, index, actor.memberId) }
        val initial = listOf(actor.memberId) + selectedParticipantIds
        initial.forEach {
            val participant = participants.saveAndFlush(
                BundleParticipant(bundleId = bundle.id, memberId = it, joinedAt = bundle.createdAt)
            )
            notifications.participantAdded(bundle, participant, actor.memberId)
        }
        val profanityState = profanityEvaluator.refreshProfanity(bundle, dictionary)
        mutations.changed(bundle, key.toString(), BundleEventType.CREATED, snapshots.content(bundle, profanityState))
        mutations.remember(actor.memberId, bundle, "CREATE", key, fingerprint)
        return snapshots.snapshot(bundle, actor.memberId)
    }

    fun get(userId: Long, bunchId: Long, bundleId: Long): BundleSnapshot =
        queryService.get(userId, bunchId, bundleId)

    fun list(userId: Long, bunchId: Long, status: BundleStatus, page: Int, size: Int): BundlePage =
        queryService.list(userId, bunchId, status, page, size)

    fun summary(userId: Long, bunchId: Long): BundleSummary =
        queryService.summary(userId, bunchId)

    @Transactional
    fun title(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        request: BundleTextRequest,
        requestId: String
    ): BundleSnapshot {
        val bundle = editable(actor, bunchId, id, request.mode)
        val dictionary = profanity.current()
        mutations.version(bundle.titleVersion, request.expectedVersion, mapOf("value" to bundle.title))
        val value = mutations.validateText { BundleText.title(request.value) }
        if (bundle.title != value) {
            val rebased = titleCrdt.rebase(bundle.titleCrdt, value)
            bundle.title = rebased.value
            bundle.titleCrdt = rebased.state
            bundle.titleVersion++
            val profanityState = profanityEvaluator.refreshProfanity(bundle, dictionary)
            mutations.changed(bundle, requestId, BundleEventType.TITLE, snapshots.titleChanges(bundle, profanityState))
            mutations.recordActivity(bundle, actor.memberId)
            notifyReady(bundle, actor.memberId)
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun mergeTitle(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        incomingState: ByteArray,
        requestId: String
    ): BundleTitleState {
        val bundle = editable(actor, bunchId, id, BundleStatus.DRAFT)
        val dictionary = profanity.current()
        val current = bundle.titleCrdt ?: titleCrdt.initialState(bundle.title)
        val merged = titleCrdt.merge(current, incomingState)
        if (!current.contentEquals(merged.state)) {
            bundle.title = merged.value
            bundle.titleCrdt = merged.state
            bundle.titleVersion++
            val profanityState = profanityEvaluator.refreshProfanity(bundle, dictionary)
            mutations.changed(bundle, requestId, BundleEventType.TITLE, snapshots.titleChanges(bundle, profanityState))
            mutations.recordActivity(bundle, actor.memberId)
            notifyReady(bundle, actor.memberId)
        }
        val profanityState = profanityEvaluator.draftProfanity(bundle, dictionary)
        return BundleTitleState(
            title = bundle.title,
            titleCrdtState = bundle.titleCrdt ?: current,
            titleVersion = bundle.titleVersion,
            titleTooLong = BundleText.titleTooLong(bundle.title),
            profanity = profanityState,
            publishBlockers = profanityEvaluator.publishBlockers(bundle, profanityState)
        )
    }

    @Transactional
    fun visibility(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        request: BundleVisibilityRequest,
        requestId: String
    ): BundleSnapshot {
        val bundle = access.lock(actor.memberId, bunchId, id)
        mutations.mode(bundle, request.mode)
        if (bundle.status == BundleStatus.DRAFT) access.requireParticipant(actor.memberId, bundle)
        else access.requireOwner(actor.memberId, bunchId)
        mutations.version(bundle.visibilityVersion, request.expectedVersion, mapOf("value" to bundle.visibility))
        if (bundle.visibility != request.value) {
            bundle.visibility = request.value
            bundle.visibilityVersion++
            mutations.changed(
                bundle,
                requestId,
                BundleEventType.VISIBILITY,
                mapOf("value" to request.value, "version" to bundle.visibilityVersion)
            )
            if (bundle.status == BundleStatus.DRAFT) {
                mutations.recordActivity(bundle, actor.memberId)
                notifyReady(bundle, actor.memberId)
            }
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun date(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        request: BundleDateRequest,
        requestId: String
    ): BundleSnapshot {
        val bundle = editable(actor, bunchId, id, request.mode)
        if (request.value?.isAfter(LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul"))) == true) {
            mutations.fail(ErrorCode.INVALID_INPUT)
        }
        if (bundle.date != request.value) {
            bundle.date = request.value
            bundle.dateVersion++
            mutations.changed(
                bundle,
                requestId,
                BundleEventType.DATE,
                mapOf("value" to bundle.date, "version" to bundle.dateVersion, "dateChips" to snapshots.dateChips(bundle))
            )
            mutations.recordActivity(bundle, actor.memberId)
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun comment(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        request: BundleTextRequest,
        requestId: String
    ): BundleSnapshot {
        val bundle = access.lock(actor.memberId, bunchId, id)
        mutations.mode(bundle, request.mode)
        access.requireParticipant(actor.memberId, bundle)
        val dictionary = profanity.current()
        val existing = comments.findByBundleIdAndMemberId(id, actor.memberId)
        mutations.version(existing?.version ?: 0, request.expectedVersion, mapOf("value" to (existing?.content ?: "")))
        val value = mutations.validateText { BundleText.comment(request.value) }
        if (value != (existing?.content ?: "")) {
            val row = existing ?: comments.save(BundleComment(bundleId = id, memberId = actor.memberId))
            row.content = value
            row.version++
            row.updatedAt = Instant.now()
            val profanityState = profanityEvaluator.refreshProfanity(bundle, dictionary)
            mutations.changed(bundle, requestId, BundleEventType.COMMENT, snapshots.commentEvent(bundle, row, profanityState))
            mutations.recordActivity(bundle, actor.memberId, comment = true)
            if (value.isNotBlank()) {
                participants.findByBundleIdAndMemberId(id, actor.memberId)?.let {
                    if (it.remindersCancelledAt == null) it.remindersCancelledAt = clock.instant()
                    pushJobs.cancelCommentReminderForMember(id, actor.memberId)
                }
            }
            notifyReady(bundle, actor.memberId)
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun addParticipant(actor: BundleActor, bunchId: Long, id: Long, memberId: Long, requestId: String): BundleSnapshot {
        val bundle = access.lock(actor.memberId, bunchId, id)
        access.requireParticipant(actor.memberId, bundle)
        access.requireMember(memberId, bunchId)
        if (!access.isParticipant(memberId, id)) {
            val dictionary = profanity.current()
            val participant = participants.saveAndFlush(
                BundleParticipant(
                    bundleId = id,
                    memberId = memberId,
                    joinedAt = clock.instant(),
                    pickInitialVersion = bundle.revision + 1
                )
            )
            // A newly added participation starts above every prior comment version. Removing
            // and re-adding a member must not let an old expectedVersion=0 save become valid.
            comments.saveAndFlush(
                BundleComment(
                    bundleId = id,
                    memberId = memberId,
                    version = bundle.revision + 1,
                    hasProhibitedWord = false
                )
            )
            val profanityState = profanityEvaluator.refreshProfanity(bundle, dictionary)
            mutations.changed(
                bundle,
                requestId,
                BundleEventType.PARTICIPANTS,
                snapshots.participantChanges(bundle, profanityState)
            )
            notifications.participantAdded(bundle, participant, actor.memberId)
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun removeParticipant(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        memberId: Long,
        requestId: String
    ): BundleSnapshot {
        val bundle = access.lock(actor.memberId, bunchId, id)
        access.requireDraftManager(actor.memberId, bundle)
        if (memberId == bundle.createdBy) mutations.fail(ErrorCode.FORBIDDEN)
        removeParticipation(bundle, memberId, requestId, actor.memberId)
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun leave(actor: BundleActor, bunchId: Long, id: Long, requestId: String): BundleSnapshot? {
        val bundle = access.lock(actor.memberId, bunchId, id)
        access.requireParticipant(actor.memberId, bundle)
        if (bundle.createdBy == actor.memberId) {
            deleteInternal(bundle, requestId)
            return null
        }
        removeParticipation(bundle, actor.memberId, requestId, actor.memberId)
        return snapshots.snapshot(bundle, actor.memberId)
    }

    @Transactional
    fun changePhotos(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        key: UUID,
        request: BundlePhotoChangesRequest
    ): BundleSnapshot {
        val bundle = editable(actor, bunchId, id, request.mode)
        val operation = "PHOTOS:$id"
        // Optional fields must not change receipts issued by older clients.
        val requestContent = linkedMapOf<String, Any>(
            "addPhotoIds" to request.addPhotoIds,
            "removeBundlePhotoIds" to request.removeBundlePhotoIds,
            "mode" to request.mode
        )
        if (request.capacityMode != BundlePhotoCapacityMode.ATOMIC_APPLY) {
            requestContent["capacityMode"] = request.capacityMode
        }
        if (request.reselectedPhotoIds.isNotEmpty()) {
            requestContent["reselectedPhotoIds"] = request.reselectedPhotoIds
        }
        val fingerprint = mutations.fingerprint(requestContent)
        mutations.replay(actor.memberId, bunchId, operation, key, fingerprint)?.let {
            return snapshots.snapshot(it, actor.memberId).copy(
                photoChangeResult = BundlePhotoChangeResult(emptyList(), emptyList(), replayed = true)
            )
        }
        if (request.addPhotoIds.size > 20 || request.removeBundlePhotoIds.size > 20 ||
            request.reselectedPhotoIds.size > 20
        ) {
            mutations.fail(ErrorCode.INVALID_INPUT)
        }
        mutations.validIds(request.addPhotoIds)
        mutations.validIds(request.removeBundlePhotoIds)
        mutations.validIds(request.reselectedPhotoIds)
        val reselectedIds = request.reselectedPhotoIds.toSet()
        if (!request.addPhotoIds.containsAll(reselectedIds)) mutations.fail(ErrorCode.INVALID_INPUT)
        val current = mutations.photoRows(id)
        // Removing a photo already removed by another editor is a no-op; a foreign ID is never accepted.
        request.removeBundlePhotoIds.forEach { removedId ->
            photos.findById(removedId).orElse(null)?.let {
                if (it.bundleId != id) mutations.fail(ErrorCode.INVALID_INPUT)
            }
        }
        val removed = current.filter { it.id in request.removeBundlePhotoIds }
        if (removed.any { it.photoId in request.addPhotoIds }) mutations.fail(ErrorCode.INVALID_INPUT)
        val kept = current.filterNot { it.id in request.removeBundlePhotoIds }
        val additions = request.addPhotoIds.filterNot { photoId ->
            photoId in reselectedIds || kept.any { it.photoId == photoId }
        }
        if (request.capacityMode == BundlePhotoCapacityMode.PARTIAL_ADD &&
            (request.removeBundlePhotoIds.isNotEmpty() || reselectedIds.isNotEmpty())
        ) {
            mutations.fail(ErrorCode.INVALID_INPUT)
        }
        if (kept.isEmpty() && additions.isEmpty()) mutations.fail(ErrorCode.BUNDLE_PHOTO_CONFLICT, snapshots.content(bundle))
        if (request.capacityMode == BundlePhotoCapacityMode.ATOMIC_APPLY && kept.size + additions.size > 20) {
            mutations.fail(ErrorCode.BUNDLE_PHOTO_CONFLICT, snapshots.content(bundle))
        }
        // Validate every submitted source before applying capacity, including overflow IDs.
        val available = if (additions.isEmpty()) {
            emptyList()
        } else {
            photoService.lockReadyPhotosForConnection(bunchId, additions)
        }
        val selected = if (request.capacityMode == BundlePhotoCapacityMode.PARTIAL_ADD) {
            available.take(20 - kept.size)
        } else {
            available
        }
        photoOrder.beforeRemoveLocked(bundle, removed)
        photos.deleteAll(removed)
        photos.flush()
        removed.forEach {
            images.releaseAfterCommit(it.imageAsset.id)
        }
        val reselected = kept.filter { it.photoId in reselectedIds }
        val final = kept.filterNot { it.photoId in reselectedIds }.toMutableList()
        val appended = selected.associate { photo ->
            photo.id to mutations.addPhoto(bundle, photo, kept.size, actor.memberId)
        } + reselected.associateBy { it.photoId }
        request.addPhotoIds.mapNotNull { appended[it] }.forEach(final::add)
        photoOrder.clearReselectedLocked(bundle, reselected)
        val reordered = final.map { it.id } != current.map { it.id }
        final.forEachIndexed { index, photo -> photo.position = index }
        if (removed.isNotEmpty() || selected.isNotEmpty() || reordered) {
            mutations.changed(bundle, key.toString(), BundleEventType.PHOTOS, snapshots.photoChanges(bundle))
            if (selected.isNotEmpty()) {
                notifications.draftActivity(actor.memberId, bundle, key.toString(), selected.size)
            }
            notifyReady(bundle, actor.memberId)
            mutations.recordActivity(bundle, actor.memberId)
        }
        mutations.remember(actor.memberId, bundle, operation, key, fingerprint)
        return snapshots.snapshot(bundle, actor.memberId).copy(
            photoChangeResult = BundlePhotoChangeResult(
                selected.map { it.id },
                additions.drop(selected.size)
            )
        )
    }

    @Transactional
    fun move(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        photoId: Long,
        request: MoveBundlePhotoRequest,
        requestId: String
    ): BundleSnapshot {
        val bundle = editable(actor, bunchId, id, request.mode)
        if (photoOrder.moveLocked(
                bundle,
                actor.memberId,
                photoId,
                request.previousBundlePhotoId,
                request.nextBundlePhotoId,
                requestId
            )
        ) {
            mutations.changed(bundle, requestId, BundleEventType.PHOTOS, snapshots.photoChanges(bundle))
            mutations.recordActivity(bundle, actor.memberId)
        }
        return snapshots.snapshot(bundle, actor.memberId)
    }

    fun validatePublish(actor: BundleActor, bunchId: Long, id: Long, key: UUID, request: PublishBundleRequest) =
        publishService.validatePublish(actor, bunchId, id, key, request)

    fun publish(actor: BundleActor, bunchId: Long, id: Long, key: UUID, request: PublishBundleRequest): BundleSnapshot =
        publishService.publish(actor, bunchId, id, key, request)

    fun editPublished(
        actor: BundleActor,
        bunchId: Long,
        id: Long,
        request: EditPublishedBundleRequest,
        requestId: String
    ): BundleSnapshot = publishService.editPublished(actor, bunchId, id, request, requestId)

    @Transactional
    fun delete(actor: BundleActor, bunchId: Long, id: Long, requestId: String) {
        val bundle = access.lock(actor.memberId, bunchId, id)
        if (bundle.status == BundleStatus.DRAFT) access.requireDraftManager(actor.memberId, bundle)
        else access.requireOwner(actor.memberId, bunchId)
        deleteInternal(bundle, requestId)
    }

    /** Trusted operations only; callers must authenticate operators before invoking this method. */
    @Transactional
    fun deleteForModeration(bundleId: Long, requestId: String) {
        if (bundleId <= 0) mutations.fail(ErrorCode.INVALID_INPUT)
        val bunchId = bundles.findBunchId(bundleId) ?: mutations.fail(ErrorCode.RESOURCE_NOT_FOUND)
        bunches.findLocked(bunchId) ?: mutations.fail(ErrorCode.RESOURCE_NOT_FOUND)
        val bundle = bundles.findLocked(bundleId) ?: mutations.fail(ErrorCode.RESOURCE_NOT_FOUND)
        mutations.mode(bundle, BundleStatus.PUBLISHED)
        deleteInternal(bundle, requestId)
    }

    /** Trusted operations only. Hides the bundle from all but its bunch, or shows it again. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun setHiddenForModeration(
        bundleId: Long,
        hidden: Boolean
    ) {
        val bundle = bundles.findById(bundleId).orElseThrow { BusinessException(ErrorCode.RESOURCE_NOT_FOUND) }
        bundle.hiddenAt = if (hidden) clock.instant() else null
    }

    /** Called by #25 inside its membership-change transaction after locking the bunch. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun memberDeparted(bunchId: Long, memberId: Long) {
        bunches.findLocked(bunchId) ?: mutations.fail(ErrorCode.RESOURCE_NOT_FOUND)
        bundles.findAllByBunchIdOrderByIdAsc(bunchId).filter { it.status == BundleStatus.DRAFT }.forEach { candidate ->
            val bundle = bundles.findLocked(candidate.id) ?: return@forEach
            if (bundle.createdBy == memberId) deleteInternal(bundle, UUID.randomUUID().toString())
            else removeParticipation(bundle, memberId, UUID.randomUUID().toString(), memberId)
        }
    }

    /** Called when the account is withdrawn: comments left in published bundles keep no text (6.2.5, 7.6.4). */
    @Transactional(propagation = Propagation.MANDATORY)
    fun clearCommentsOf(memberId: Long) {
        comments.clearContentByMemberId(memberId)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun beforePhotoDelete(photoId: Long) {
        val references = photos.findAllByPhotoIdOrderByBundleIdAscIdAsc(photoId)
        references.groupBy { it.bundleId }.toSortedMap().forEach { (bundleId, rows) ->
            val bundle = bundles.findLocked(bundleId) ?: return@forEach
            if (bundle.status == BundleStatus.PUBLISHED) {
                rows.forEach { it.photoId = null }
                // Source metadata is part of snapshots; retained image and order remain unchanged.
                mutations.changed(bundle, UUID.randomUUID().toString(), BundleEventType.PHOTOS, snapshots.photoChanges(bundle))
            } else {
                photoOrder.beforeRemoveLocked(bundle, rows)
                photos.deleteAll(rows)
                photos.flush()
                val remaining = mutations.photoRows(bundleId)
                if (remaining.isEmpty()) {
                    deleteInternal(bundle, UUID.randomUUID().toString())
                } else {
                    remaining.forEachIndexed { index, photo -> photo.position = index }
                    mutations.changed(bundle, UUID.randomUUID().toString(), BundleEventType.PHOTOS, snapshots.photoChanges(bundle))
                }
            }
        }
        photos.flush()
    }

    internal fun dateChips(bundle: Bundle): List<LocalDate> = snapshots.dateChips(bundle)

    private fun editable(actor: BundleActor, bunchId: Long, id: Long, expected: BundleStatus): Bundle {
        val bundle = access.lock(actor.memberId, bunchId, id)
        mutations.mode(bundle, expected)
        if (bundle.status == BundleStatus.DRAFT) access.requireParticipant(actor.memberId, bundle)
        else {
            access.requireOwner(actor.memberId, bunchId)
            mutations.fail(ErrorCode.BUNDLE_STATE_CONFLICT, mapOf("status" to bundle.status))
        }
        return bundle
    }

    private fun removeParticipation(bundle: Bundle, memberId: Long, requestId: String, actorId: Long) {
        val row = participants.findByBundleIdAndMemberId(bundle.id, memberId) ?: return
        publishPreparations.invalidateParticipantSnapshots(bundle.id, memberId)
        val dictionary = profanity.current()
        pushJobs.cancelCommentReminderForMember(bundle.id, memberId)
        participants.delete(row)
        comments.findByBundleIdAndMemberId(bundle.id, memberId)?.let(comments::delete)
        participants.flush()
        comments.flush()
        val profanityState = profanityEvaluator.refreshProfanity(bundle, dictionary)
        mutations.changed(
            bundle,
            requestId,
            BundleEventType.PARTICIPANTS,
            snapshots.participantChanges(bundle, profanityState) + ("removedCommentMemberIds" to listOf(memberId))
        )
        notifications.participantRemoved(bundle, memberId, actorId)
        if (participants.findAllByBundleIdOrderByJoinedAtAscIdAsc(bundle.id).size == 1) {
            notifications.participantsInsufficient(bundle, actorId)
        }
        notifyReady(bundle, actorId)
    }

    private fun deleteInternal(bundle: Bundle, requestId: String) {
        pushJobs.cancelCommentRemindersForBundle(bundle.id)
        val assets = mutations.photoRows(bundle.id).map { it.imageAsset.id }.distinct()
        bundle.revision++
        events.publishEvent(
            BundleChangedEvent(
                bunchId = bundle.bunchId,
                bundleId = bundle.id,
                revision = bundle.revision,
                requestId = requestId,
                type = BundleEventType.DELETED,
                changes = null
            )
        )
        bundles.delete(bundle)
        bundles.flush()
        assets.forEach(images::releaseAfterCommit)
    }

    private fun notifyReady(bundle: Bundle, actorId: Long) {
        if (bundle.status == BundleStatus.DRAFT && bundle.publishReadyNotifiedAt == null &&
            profanityEvaluator.publishBlockers(bundle).isEmpty()
        ) {
            bundle.publishReadyNotifiedAt = clock.instant()
            notifications.readyToPublish(bundle, actorId)
        }
    }
}
