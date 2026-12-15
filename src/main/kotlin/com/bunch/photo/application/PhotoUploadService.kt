package com.bunch.photo.application

import com.bunch.bunch.domain.Bunch
import com.bunch.bunch.domain.BunchMembership
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageFingerprint
import com.bunch.global.image.ImageQuality
import com.bunch.global.image.ImageQualityGrade
import com.bunch.global.image.ImageUploadLimiter
import com.bunch.global.image.PhotoImage
import com.bunch.global.image.PhotoImageStorage
import com.bunch.global.image.StoredImage
import com.bunch.image.application.ImageAssetService
import com.bunch.image.domain.ImageAssetRepository
import com.bunch.member.domain.Member
import com.bunch.member.domain.MemberRepository
import com.bunch.photo.domain.DateSource
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoImageFingerprint
import com.bunch.photo.domain.PhotoImageFingerprintRepository
import com.bunch.photo.domain.PhotoRecoFeatureRepository
import com.bunch.photo.domain.PhotoRepository
import com.bunch.photo.domain.PhotoUploadKind
import com.bunch.photo.domain.PhotoUploader
import com.bunch.photo.domain.PhotoUploaderRepository
import com.bunch.photo.domain.ProcessingStatus
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.time.Instant
import java.util.UUID

/**
 * Handles photo inspection, external R2 upload outside DB transactions, and duplicate-photo deduplication.
 */
@Service
class PhotoUploadService(
    private val members: MemberRepository,
    private val memberships: BunchMembershipRepository,
    private val bunches: BunchRepository,
    private val photos: PhotoRepository,
    private val uploaders: PhotoUploaderRepository,
    private val fingerprints: PhotoImageFingerprintRepository,
    private val recoFeatures: PhotoRecoFeatureRepository,
    private val imageAssets: ImageAssetService,
    private val imageAssetRepository: ImageAssetRepository,
    private val storage: PhotoImageStorage,
    private val imageQuality: ImageQuality,
    private val events: ApplicationEventPublisher,
    private val entityManager: EntityManager,
    transactionManager: PlatformTransactionManager
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    fun upload(command: PhotoUploadCommand, photo: MultipartFile): PhotoUploadResult =
        ImageUploadLimiter.withPermit {
            upload(command, storage.inspect(photo))
        }

    fun upload(command: PhotoUploadCommand, image: PhotoImage): PhotoUploadResult {
        validateCommand(command)
        val hash = Sha256.hex(image.bytes)
        // Decoding the image takes a while, so it is read outside the transactions that hold the locks: before the
        // first one only when an original hash is to be checked against a stored photo, otherwise after it.
        val checked = if (command.originalFileHash != null) ImageFingerprint.of(image.bytes) else null

        val shared = transaction.execute<PhotoUploadResult?> { beforeUpload(command, hash, checked) }
        if (shared != null) return shared

        val fingerprint = checked ?: ImageFingerprint.of(image.bytes)
        // Like the fingerprint, the quality is only a feature of a new photo: an image that cannot be read gives none,
        // and the upload still succeeds.
        val quality = imageQuality.of(image)
        val file = storage.upload(image)
        val result = try {
            transaction.execute<PhotoUploadResult> { saveUpload(command, image, hash, file, fingerprint, quality) }!!
        } catch (ex: Exception) {
            discardUnlessSaved(file)
            throw ex
        }
        // Someone stored the same file while this one was uploading; the new copy is not used.
        if (result.kind != PhotoUploadKind.STORED) storage.delete(file.objectKey)
        return result
    }

    /**
     * Checks command fields, bunch membership, and limits before issuing a presigned PUT URL, and
     * short-circuits with MERGED/ALREADY_UPLOADED when an exact [fileHash] match already exists.
     */
    internal fun precheckAndTryJoinByFileHash(
        command: PhotoUploadCommand,
        fileHash: String?
    ): PhotoUploadResult? {
        validateCommand(command)
        if (fileHash != null && !Photo.isSha256Hex(fileHash)) fail(ErrorCode.INVALID_INPUT)
        return transaction.execute {
            val locked = lockForUpload(command)
            if (fileHash != null) {
                photos.findByBunchIdAndFileHash(command.bunchId, fileHash)
                    ?.let { return@execute joinUpload(locked, command, it) }
            }
            requireRoomForNewPhoto(command)
            null
        }
    }

    internal fun <T> withBatchUploadLock(
        memberId: Long,
        bunchId: Long,
        uploadBatchId: UUID,
        now: Instant,
        block: (BatchUploadAccess) -> T
    ): T = transaction.execute {
        val locked = lockForUpload(memberId, bunchId, uploadBatchId)
        val today = PhotoUploadLimits.startOfUploadDay(now)
        val access = BatchUploadAccess(
            bunchId = bunchId,
            memberId = memberId,
            locked = locked,
            committedBunchPhotos = photos.countByBunchId(bunchId),
            committedDailyUploaders = uploaders.countByMemberInBunchSince(memberId, bunchId, today),
            committedBatchUploaders = uploaders.countByMemberIdAndUploadBatchId(memberId, uploadBatchId)
        )
        block(access)
    }!!

    internal fun validateCommand(command: PhotoUploadCommand) {
        // Photo rejects a time without a date, which would otherwise surface as a server error.
        if (command.capturedTime != null && command.capturedDate == null) fail(ErrorCode.INVALID_INPUT)
        // The milliseconds are a part of the capture time, so they mean nothing without it.
        if (command.capturedMillis != null && command.capturedTime == null) fail(ErrorCode.INVALID_INPUT)
        if (command.originalFileHash != null && !Photo.isSha256Hex(command.originalFileHash)) {
            fail(ErrorCode.INVALID_INPUT)
        }
    }

    private fun beforeUpload(command: PhotoUploadCommand, hash: String, fingerprint: Long?): PhotoUploadResult? {
        val locked = lockForUpload(command)
        findSamePhoto(command, hash, fingerprint).photo?.let { return joinUpload(locked, command, it) }
        requireRoomForNewPhoto(command)
        return null
    }

    private fun saveUpload(
        command: PhotoUploadCommand,
        image: PhotoImage,
        hash: String,
        file: StoredImage,
        fingerprint: Long?,
        quality: ImageQualityGrade?
    ): PhotoUploadResult {
        val locked = lockForUpload(command)
        val same = findSamePhoto(command, hash, fingerprint)
        same.photo?.let { return joinUpload(locked, command, it) }
        requireRoomForNewPhoto(command)

        val photo = photos.save(
            Photo(
                bunch = locked.bunch,
                imageAsset = imageAssets.store(file),
                fileHash = hash,
                processingStatus = ProcessingStatus.READY,
                capturedDate = command.capturedDate,
                capturedTime = command.capturedTime,
                dateSource = if (command.capturedDate == null) DateSource.UNKNOWN else DateSource.EXIF,
                // A bunch keeps one photo per original hash, so a hash another photo already owns is not stored again.
                originalFileHash = command.originalFileHash.takeUnless { same.originalHashTaken },
                capturedUtcOffset = command.capturedUtcOffset,
                capturedMillis = command.capturedMillis,
                // Measured from the image itself, not told by the app. A joining upload leaves the stored size alone.
                width = image.width,
                height = image.height
            )
        )
        // Every new photo gets its row, so the features that come later have a place to be filled in (4-5).
        recoFeatures.fillSource(photo.id, command.sourceType?.name)
        command.deviceModel?.let { recoFeatures.fillDeviceModel(photo.id, it) }
        quality?.let { recoFeatures.fillQuality(photo.id, it.name) }
        fingerprint?.let { fingerprints.save(PhotoImageFingerprint(photo.id, it)) }
        uploaders.save(PhotoUploader(photo = photo, member = locked.member, uploadBatchId = command.uploadBatchId))
        locked.membership.recordActivity()
        events.publishEvent(PhotoChangedEvent(command.bunchId, photo.capturedDate, photoAdded = true))
        return PhotoUploadResult(photo.id, PhotoUploadKind.STORED)
    }

    /**
     * The photo of the bunch this upload is the same as, if there is one. The original hash comes first, because the
     * shrunk file of one original differs from device to device. It is the app's word and cannot be checked here, so
     * it only counts when the pictures also look alike. Everything else is told apart by the shrunk file.
     */
    private fun findSamePhoto(command: PhotoUploadCommand, hash: String, fingerprint: Long?): SamePhoto {
        val original = command.originalFileHash?.let { photos.findByBunchIdAndOriginalFileHash(command.bunchId, it) }
        if (original != null && looksAlike(command.bunchId, original, fingerprint)) return SamePhoto(original, true)
        return SamePhoto(photos.findByBunchIdAndFileHash(command.bunchId, hash), original != null)
    }

    // A wrong original hash must not join pictures that are plainly different. A photo without a stored fingerprint
    // cannot be compared and is trusted.
    private fun looksAlike(bunchId: Long, existing: Photo, incoming: Long?): Boolean {
        val stored = fingerprints.findById(existing.id).orElse(null)?.fingerprint
        if (stored == null || incoming == null) return true
        val difference = java.lang.Long.bitCount(stored xor incoming)
        if (difference <= PhotoUploadLimits.MAX_ORIGINAL_HASH_FINGERPRINT_DIFFERENCE) {
            logger.debug(
                "Original hash match accepted: bunchId={} photoId={} difference={}",
                bunchId,
                existing.id,
                difference
            )
            return true
        }
        logger.warn(
            "Original hash match rejected, the images differ: bunchId={} photoId={} difference={} limit={}",
            bunchId,
            existing.id,
            difference,
            PhotoUploadLimits.MAX_ORIGINAL_HASH_FINGERPRINT_DIFFERENCE
        )
        return false
    }

    // The existing photo is not changed: the uploader list grows, and what the first upload did not say (the UTC
    // offset, the milliseconds, the original type, the device model) is filled in. A value that is already known is
    // never replaced.
    private fun joinUpload(locked: UploadLocks, command: PhotoUploadCommand, existing: Photo): PhotoUploadResult {
        val photo = photos.findAllLockedByIdInOrderByIdAsc(listOf(existing.id)).singleOrNull()
            ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        fillJoinMetadata(command, photo.id)
        if (uploaders.existsByPhotoIdAndMemberId(photo.id, command.memberId)) {
            return PhotoUploadResult(photo.id, PhotoUploadKind.ALREADY_UPLOADED)
        }
        requireRoomForMember(command)
        uploaders.save(PhotoUploader(photo = photo, member = locked.member, uploadBatchId = command.uploadBatchId))
        locked.membership.recordActivity()
        events.publishEvent(PhotoChangedEvent(command.bunchId, photo.capturedDate, photoAdded = false))
        return PhotoUploadResult(photo.id, PhotoUploadKind.MERGED)
    }

    private fun fillJoinMetadata(command: PhotoUploadCommand, photoId: Long) {
        command.capturedUtcOffset?.let { photos.fillUtcOffset(photoId, it) }
        command.capturedMillis?.let { photos.fillCapturedMillis(photoId, it) }
        command.sourceType?.let { recoFeatures.fillSource(photoId, it.name) }
        command.deviceModel?.let { recoFeatures.fillDeviceModel(photoId, it) }
    }

    private fun lockForUpload(command: PhotoUploadCommand): UploadLocks =
        lockForUpload(command.memberId, command.bunchId, command.uploadBatchId)

    private fun lockForUpload(memberId: Long, bunchId: Long, uploadBatchId: UUID): UploadLocks {
        // Always before the bunch lock. Hash collisions only serialize unrelated batches.
        entityManager.createNativeQuery("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:batch, 0))")
            .setParameter("batch", "photo-upload-batch:$memberId:$uploadBatchId")
            .singleResult
        val bunch = bunches.findLocked(bunchId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        val member = members.findById(memberId).orElse(null)?.requireCompleted()
            ?: fail(ErrorCode.USER_NOT_FOUND)
        val membership = memberships.findByMemberIdAndBunchIdAndStatus(memberId, bunchId)
            ?: fail(ErrorCode.FORBIDDEN)
        return UploadLocks(member, bunch, membership)
    }

    private fun requireRoomForNewPhoto(command: PhotoUploadCommand) {
        if (photos.countByBunchId(command.bunchId) >= PhotoUploadLimits.MAX_PHOTOS_PER_BUNCH) {
            fail(ErrorCode.PHOTO_BUNCH_LIMIT_EXCEEDED)
        }
        requireRoomForMember(command)
    }

    private fun requireRoomForMember(command: PhotoUploadCommand) {
        val today = PhotoUploadLimits.startOfUploadDay(Instant.now())
        if (uploaders.countByMemberInBunchSince(command.memberId, command.bunchId, today) >=
            PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY
        ) {
            fail(ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED)
        }
        if (uploaders.countByMemberIdAndUploadBatchId(command.memberId, command.uploadBatchId) >=
            PhotoUploadLimits.MAX_PHOTOS_PER_BATCH
        ) {
            fail(ErrorCode.PHOTO_BATCH_LIMIT_EXCEEDED)
        }
    }

    // A failed commit can still have succeeded, so the file is removed only when no asset row owns it.
    private fun discardUnlessSaved(file: StoredImage) {
        try {
            if (!imageAssetRepository.existsByObjectKey(file.objectKey)) storage.delete(file.objectKey)
        } catch (_: RuntimeException) {
            logger.warn("Uploaded photo file cleanup skipped: objectKey={}", file.objectKey)
        }
    }

    private fun fail(errorCode: ErrorCode): Nothing = throw BusinessException(errorCode)

    internal sealed interface BatchJoinOutcome {
        data class AlreadyUploaded(val photoId: Long) : BatchJoinOutcome
        data class Merged(val photoId: Long) : BatchJoinOutcome
        data class Rejected(val errorCode: ErrorCode) : BatchJoinOutcome
    }

    internal inner class BatchUploadAccess(
        private val bunchId: Long,
        private val memberId: Long,
        private val locked: UploadLocks,
        val committedBunchPhotos: Long,
        val committedDailyUploaders: Long,
        val committedBatchUploaders: Long
    ) {
        fun validateCommand(command: PhotoUploadCommand) {
            this@PhotoUploadService.validateCommand(command)
        }

        fun isPhotoUploadedByMember(photoId: Long): Boolean =
            uploaders.existsByPhotoIdAndMemberId(photoId, memberId)

        fun findPhotoByFileHash(fileHash: String): Photo? =
            photos.findByBunchIdAndFileHash(bunchId, fileHash)

        fun joinExistingPhoto(
            command: PhotoUploadCommand,
            existing: Photo,
            checkMergeLimit: () -> ErrorCode?
        ): BatchJoinOutcome {
            val alreadyUploaded = uploaders.existsByPhotoIdAndMemberId(existing.id, command.memberId)
            if (!alreadyUploaded) {
                checkMergeLimit()?.let { return BatchJoinOutcome.Rejected(it) }
            }
            val photo = photos.findAllLockedByIdInOrderByIdAsc(listOf(existing.id)).singleOrNull()
                ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
            fillJoinMetadata(command, photo.id)
            if (alreadyUploaded) {
                return BatchJoinOutcome.AlreadyUploaded(photo.id)
            }
            uploaders.save(PhotoUploader(photo = photo, member = locked.member, uploadBatchId = command.uploadBatchId))
            locked.membership.recordActivity()
            events.publishEvent(PhotoChangedEvent(command.bunchId, photo.capturedDate, photoAdded = false))
            return BatchJoinOutcome.Merged(photo.id)
        }
    }

    internal class UploadLocks(val member: Member, val bunch: Bunch, val membership: BunchMembership)

    // The photo an upload is the same as, and whether the bunch already has a photo with the upload's original hash.
    private class SamePhoto(val photo: Photo?, val originalHashTaken: Boolean)
}
