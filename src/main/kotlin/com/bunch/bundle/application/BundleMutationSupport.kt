package com.bunch.bundle.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bundle.api.dto.BundleChangedEvent
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleEventType
import com.bunch.bundle.domain.BundlePhoto
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleRequest
import com.bunch.bundle.domain.BundleRequestRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.photo.domain.Photo
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID

/** Shared write-path helpers for bundle idempotency, revisions, validation, and photo row attachment. */
@Component
class BundleMutationSupport(
    private val bundles: BundleRepository,
    private val photos: BundlePhotoRepository,
    private val requests: BundleRequestRepository,
    private val memberships: BunchMembershipRepository,
    private val events: ApplicationEventPublisher,
    private val mapper: ObjectMapper,
    private val clock: Clock
) {
    fun replay(userId: Long, bunchId: Long, operation: String, key: UUID, fingerprint: String): Bundle? {
        val previous = requests.findByBunchIdAndMemberIdAndOperationAndRequestKey(
            bunchId, userId, operation, key
        ) ?: return null
        if (previous.fingerprint != fingerprint) fail(ErrorCode.IDEMPOTENCY_CONFLICT)
        return bundles.findById(previous.bundleId).orElseThrow { BusinessException(ErrorCode.RESOURCE_NOT_FOUND) }
    }

    fun remember(userId: Long, bundle: Bundle, operation: String, key: UUID, fingerprint: String) {
        requests.save(
            BundleRequest(
                bunchId = bundle.bunchId,
                memberId = userId,
                operation = operation,
                requestKey = key,
                fingerprint = fingerprint,
                bundleId = bundle.id,
                revision = bundle.revision
            )
        )
    }

    fun changed(bundle: Bundle, requestId: String, type: BundleEventType, changes: Any?) {
        bundle.revision++
        bundle.updatedAt = clock.instant()
        // All fields in changes are immutable DTO values, captured before the transaction completes.
        events.publishEvent(BundleChangedEvent(bundle.bunchId, bundle.id, bundle.revision, requestId, type, changes))
    }

    fun recordActivity(bundle: Bundle, memberId: Long, comment: Boolean = false) {
        if (bundle.status == BundleStatus.DRAFT || comment) {
            memberships.findByMemberIdAndBunchIdAndStatus(memberId, bundle.bunchId)
                ?.recordActivity(bundle.updatedAt)
        }
    }

    fun addPhoto(bundle: Bundle, photo: Photo, position: Int, userId: Long): BundlePhoto = photos.saveAndFlush(
        BundlePhoto(
            bundleId = bundle.id,
            photoId = photo.id,
            imageAsset = photo.imageAsset,
            position = position,
            addedBy = userId
        )
    )

    fun photoRows(id: Long): List<BundlePhoto> = photos.findAllByBundleIdOrderByPositionAscIdAsc(id)

    fun mode(bundle: Bundle, expected: BundleStatus) {
        if (bundle.status != expected) fail(ErrorCode.BUNDLE_STATE_CONFLICT, mapOf("status" to bundle.status))
    }

    fun version(current: Long, expected: Long, values: Map<String, Any?>) {
        if (current != expected) fail(ErrorCode.BUNDLE_VERSION_CONFLICT, values + ("version" to current))
    }

    fun validIds(ids: List<Long>) {
        if (ids.any { it <= 0 } || ids.distinct().size != ids.size) fail(ErrorCode.INVALID_INPUT)
    }

    fun validateText(block: () -> String): String = try {
        block()
    } catch (_: IllegalArgumentException) {
        fail(ErrorCode.INVALID_INPUT)
    }

    fun fingerprint(value: Any): String = Sha256.hex(mapper.writeValueAsBytes(value))

    fun fail(code: ErrorCode, detail: Any? = null): Nothing = throw BusinessException(code, detail)
}
