package com.bunch.bunch.application

import com.bunch.bunch.api.dto.BunchHomeChangedEvent
import com.bunch.bunch.domain.Bunch
import com.bunch.bunch.domain.BunchActionOperation
import com.bunch.bunch.domain.BunchActionRequest
import com.bunch.bunch.domain.BunchMembership
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bunch.domain.MembershipRole
import com.bunch.bunch.domain.MembershipStatus
import com.bunch.bunch.api.dto.BunchDeletionRequest
import com.bunch.bunch.api.dto.BunchDepartureResponse
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.application.BundleRealtimeService
import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.image.application.ImageAssetService
import com.bunch.member.domain.MemberRepository
import com.bunch.notification.domain.NotificationTargetKind
import com.bunch.notification.domain.NotificationType
import com.bunch.notification.domain.NotificationTarget
import com.bunch.push.application.PushJobWriter
import com.bunch.social.domain.BunchFollowRepository
import com.bunch.photo.domain.Photo
import com.bunch.photo.application.PhotoService
import jakarta.persistence.EntityManager
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Service
class BunchDeletionService(
    private val members: MemberRepository,
    private val bunches: BunchRepository,
    private val memberships: BunchMembershipRepository,
    private val follows: BunchFollowRepository,
    private val actions: BunchActionSupport,
    private val accessNotices: BunchAccessNoticeService,
    private val bundles: BundleRepository,
    private val bundlePhotos: BundlePhotoRepository,
    private val photoService: PhotoService,
    private val imageAssets: ImageAssetService,
    private val pushJobs: PushJobWriter,
    private val realtimeSessions: BundleRealtimeService,
    private val entityManager: EntityManager,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
    private val suspensions: BunchSuspensionGuard
) {
    @Transactional
    fun delete(
        userId: Long,
        bunchId: Long,
        requestKey: UUID,
        request: BunchDeletionRequest
    ): BunchDepartureResponse {
        validateInput(bunchId, requestKey, request)
        members.findLockedById(userId)?.requireCompleted()
            ?: fail(ErrorCode.USER_NOT_FOUND)
        val now = clock.instant()
        val normalizedConfirmation = request.confirmation.trim()
        val fingerprint = fingerprint(
            request.actorMembershipId,
            request.expectedMembershipVersion,
            normalizedConfirmation
        )

        actions.purgeExpiredForBunch(bunchId, now)
        actions.findActive(
            memberId = userId,
            bunchId = bunchId,
            operation = BunchActionOperation.DELETE,
            requestKey = requestKey,
            fingerprint = fingerprint,
            now = now
        )?.let { return replay(it, userId) }

        val bunch = bunches.findLocked(bunchId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        val actor = actions.requireActiveActor(bunch, userId, request.actorMembershipId)
        if (actor.role != MembershipRole.OWNER) fail(ErrorCode.FORBIDDEN)
        if (bunch.membershipVersion != request.expectedMembershipVersion) {
            fail(
                ErrorCode.BUNCH_MEMBERSHIP_VERSION_CONFLICT,
                mapOf("membershipVersion" to bunch.membershipVersion)
            )
        }
        // A suspended bunch may be deleted only by a main manager who is alone in it (5.2.6 logic 5,
        // admin 9.3.12 logic 3). Judged under the bunch lock, so nobody joins in between.
        if (memberships.countByBunchIdAndStatus(bunchId) > 1) suspensions.requireNotSuspended(bunchId)

        val bunchName = bunch.name
        val recipients = memberships
            .findAllByBunchIdAndStatus(bunchId, MembershipStatus.ACTIVE)
            .filterNot { it.member.id == userId }
            .map { Recipient(it.member.id, it.id, it) }
        val assets = collectAssetIds(bunch)
        val bundleIds = bundles.findAllByBunchIdOrderByIdAsc(bunchId).map { it.id }
        val photoUploaderMemberIds = uploaderMemberIds(bunchId)
        val savedNotices = recipients.map { recipient ->
            accessNotices.recordDeletion(bunch, recipient.membership, now)
        }

        bundleIds.forEach { bundles.findLocked(it) }
        bundleIds.forEach(pushJobs::cancelCommentRemindersForBundle)
        photoUploaderMemberIds.forEach { memberId ->
            photoService.removeAllUploaders(bunchId, memberId)
        }
        requireNoPhotosRemain(bunchId)

        follows.findApprovedPeerIds(bunchId).forEach { events.publishEvent(BunchHomeChangedEvent(it)) }
        bunch.profileImageAsset = null
        bunches.flush()
        // Managed memberships/photos still point at the soon-to-be-deleted bunch. Let their
        // explicit cleanup flush first, then remove those references from the persistence
        // context before relying on the existing database cascade for the aggregate root.
        entityManager.clear()
        bunches.deleteById(bunchId)
        bunches.flush()
        entityManager.clear()

        recipients.zip(savedNotices).forEach { (recipient, notice) ->
            pushJobs.enqueueDetached(
                recipientMemberIds = listOf(recipient.memberId),
                bunchId = bunchId,
                type = NotificationType.BUNCH_DELETED,
                dedupeKey = "BUNCH_DELETED:$bunchId:${recipient.membershipId}",
                title = "[$bunchName] 번치가 삭제됐어요",
                body = "관리자가 번치를 영구 삭제했어요.",
                target = NotificationTarget(
                    kind = NotificationTargetKind.ACCESS_NOTICE,
                    bunchId = bunchId,
                    noticeId = notice.id
                ),
                now = now
            )
        }

        val result = resultMap(bunchId, actor.id)
        actions.record(
            memberId = userId,
            bunchId = bunchId,
            actorMembershipId = actor.id,
            operation = BunchActionOperation.DELETE,
            requestKey = requestKey,
            fingerprint = fingerprint,
            result = result,
            now = now,
            retention = ACCESS_NOTICE_RETENTION
        )
        assets.forEach(imageAssets::releaseAfterCommit)
        registerRealtimeCleanupAfterCommit(bunchId)

        return BunchDepartureResponse(
            bunchId = bunchId,
            departedMembershipId = actor.id,
            outcome = DELETED,
            defaultBunchId = defaultBunchId(userId)
        )
    }

    private fun replay(
        previous: BunchActionRequest,
        userId: Long
    ): BunchDepartureResponse {
        val result = previous.result
        return BunchDepartureResponse(
            bunchId = result.longValue("bunchId") ?: previous.bunchId,
            departedMembershipId = result.longValue("departedMembershipId") ?: previous.actorMembershipId,
            outcome = result["outcome"]?.toString() ?: DELETED,
            defaultBunchId = defaultBunchId(userId)
        )
    }

    private fun collectAssetIds(bunch: Bunch): Set<Long> {
        val sourceAssets = entityManager.createQuery(
            "select photo from Photo photo join fetch photo.imageAsset " +
                "where photo.bunch.id = :bunchId order by photo.id",
            Photo::class.java
        )
            .setParameter("bunchId", bunch.id)
            .resultList
            .map { it.imageAsset.id }

        val bundleAssets = bundles.findAllByBunchIdOrderByIdAsc(bunch.id)
            .flatMap { bundlePhotos.findAllByBundleIdOrderByPositionAscIdAsc(it.id) }
            .map { it.imageAsset.id }

        return buildSet {
            bunch.profileImageAsset?.id?.let(::add)
            addAll(sourceAssets)
            addAll(bundleAssets)
        }
    }

    private fun uploaderMemberIds(bunchId: Long): List<Long> = entityManager.createQuery(
        "select distinct uploader.member.id from PhotoUploader uploader " +
            "where uploader.photo.bunch.id = :bunchId order by uploader.member.id",
        Long::class.javaObjectType
    )
        .setParameter("bunchId", bunchId)
        .resultList

    private fun requireNoPhotosRemain(bunchId: Long) {
        val remaining = entityManager.createQuery(
            "select count(photo) from Photo photo where photo.bunch.id = :bunchId",
            Long::class.java
        )
            .setParameter("bunchId", bunchId)
            .singleResult
        if (remaining != 0L) fail(ErrorCode.INTERNAL_ERROR)
    }

    private fun resultMap(bunchId: Long, membershipId: Long): Map<String, Any?> = mapOf(
        "bunchId" to bunchId,
        "departedMembershipId" to membershipId,
        "outcome" to DELETED
    )

    private fun defaultBunchId(userId: Long): Long? =
        memberships.findFirstByMemberIdAndStatusOrderByLastUsedAtDescIdDesc(userId)?.bunch?.id

    private fun registerRealtimeCleanupAfterCommit(bunchId: Long) {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
            object : org.springframework.transaction.support.TransactionSynchronization {
                override fun afterCommit() {
                    realtimeSessions.disconnectBunch(bunchId)
                }
            }
        )
    }

    private fun validateInput(
        bunchId: Long,
        requestKey: UUID,
        request: BunchDeletionRequest
    ) {
        if (
            bunchId <= 0L ||
            requestKey == UUID(0L, 0L) ||
            request.actorMembershipId <= 0L ||
            request.expectedMembershipVersion < 0L ||
            request.confirmation.trim() != DELETE_CONFIRMATION
        ) {
            fail(ErrorCode.INVALID_INPUT)
        }
    }

    private fun fingerprint(vararg values: Any): String = Sha256.lengthPrefixed(*values)

    private fun fail(code: ErrorCode, detail: Any? = null): Nothing =
        throw BusinessException(code, detail)

    private data class Recipient(
        val memberId: Long,
        val membershipId: Long,
        val membership: BunchMembership
    )

    companion object {
        // The account withdrawal deletes a bunch it is alone in with the same confirmation text (7.6.4).
        const val DELETE_CONFIRMATION = "삭제하기"
        private const val DELETED = "DELETED"
        private val ACCESS_NOTICE_RETENTION: Duration = Duration.ofDays(30)
    }
}

private fun Map<String, Any?>.longValue(key: String): Long? = when (val value = this[key]) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}
