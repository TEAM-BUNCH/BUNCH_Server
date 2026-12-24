package com.bunch.photo.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.bunch.domain.MembershipRole
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.PhotoImage
import com.bunch.image.application.ImageAssetService
import com.bunch.member.domain.MemberRepository
import com.bunch.photo.api.dto.PhotoDateChangeRequest
import com.bunch.photo.api.dto.PhotoDateChangeResponse
import com.bunch.photo.api.dto.PhotoDeleteResponse
import com.bunch.photo.api.dto.PhotoDetailResponse
import com.bunch.photo.api.dto.PhotoListResponse
import com.bunch.photo.api.dto.PhotoPresignBatchRequest
import com.bunch.photo.api.dto.PhotoPresignBatchResponse
import com.bunch.photo.api.dto.PhotoPresignResponse
import com.bunch.photo.api.dto.PhotoUndatedResponse
import com.bunch.photo.api.dto.PhotoUploadStatusListResponse
import com.bunch.photo.api.dto.PhotoUploadStatusResponse
import com.bunch.photo.domain.DateSource
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoRepository
import com.bunch.photo.domain.PhotoUploaderRepository
import com.bunch.photo.domain.ProcessingStatus
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.multipart.MultipartFile
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The photos of a bunch: facade for upload/query services plus photo writes (delete, date edit, connection locks).
 *
 * Every write locks the bunch first, then the photos in ascending ID order, then the uploaders.
 */
@Service
class PhotoService(
    private val members: MemberRepository,
    private val memberships: BunchMembershipRepository,
    private val bunches: BunchRepository,
    private val photos: PhotoRepository,
    private val uploaders: PhotoUploaderRepository,
    private val imageAssets: ImageAssetService,
    private val events: ApplicationEventPublisher,
    private val deletionCallbacks: ObjectProvider<PhotoFinalDeletionCallback>,
    private val photoUpload: PhotoUploadService,
    private val photoPresignedUpload: PhotoPresignedUploadService,
    private val photoQuery: PhotoQueryService
) {
    /** Reads a complete, READY photo selection in the caller's requested order. */
    fun findReadyPhotosForBunch(
        bunchId: Long,
        photoIds: Collection<Long>
    ): List<Photo> = photoQuery.findReadyPhotosForBunch(bunchId, photoIds)

    /**
     * Locks the bunch first and then all requested photos in ascending ID order.
     * Bundle creation or connection must use this method inside its write transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockReadyPhotosForConnection(
        bunchId: Long,
        photoIds: Collection<Long>
    ): List<Photo> {
        val requestedIds = PhotoSelectionSupport.normalizeIds(photoIds, allowEmpty = false)
        lockBunch(bunchId)

        return PhotoSelectionSupport.validateReadySelection(
            bunchId = bunchId,
            requestedIds = requestedIds,
            found = photos.findAllLockedByIdInOrderByIdAsc(requestedIds)
        )
    }

    fun upload(command: PhotoUploadCommand, photo: MultipartFile): PhotoUploadResult =
        photoUpload.upload(command, photo)

    fun upload(command: PhotoUploadCommand, image: PhotoImage): PhotoUploadResult =
        photoUpload.upload(command, image)

    fun presignUpload(
        command: PhotoUploadCommand,
        contentType: String,
        contentLength: Long,
        fileHash: String?
    ): PhotoPresignResponse = photoPresignedUpload.presign(command, contentType, contentLength, fileHash)

    fun presignUploadBatch(
        userId: Long,
        bunchId: Long,
        request: PhotoPresignBatchRequest
    ): PhotoPresignBatchResponse = photoPresignedUpload.presignBatch(userId, bunchId, request)

    fun completeUpload(userId: Long, bunchId: Long, uploadId: UUID): PhotoUploadStatusResponse =
        photoPresignedUpload.complete(userId, bunchId, uploadId)

    fun completeUploadBatch(
        userId: Long,
        bunchId: Long,
        uploadIds: List<UUID>
    ): PhotoUploadStatusListResponse = photoPresignedUpload.completeBatch(userId, bunchId, uploadIds)

    fun getUploadStatus(userId: Long, bunchId: Long, uploadId: UUID): PhotoUploadStatusResponse =
        photoPresignedUpload.getStatus(userId, bunchId, uploadId)

    fun getUploadStatuses(userId: Long, bunchId: Long, uploadIds: List<UUID>): PhotoUploadStatusListResponse =
        photoPresignedUpload.getStatuses(userId, bunchId, uploadIds)

    fun list(userId: Long, bunchId: Long, uploaderId: Long?, cursor: String?, size: Int): PhotoListResponse =
        photoQuery.list(userId, bunchId, uploaderId, cursor, size)

    fun listUndated(userId: Long, bunchId: Long, uploaderId: Long?, cursor: String?, size: Int): PhotoUndatedResponse =
        photoQuery.listUndated(userId, bunchId, uploaderId, cursor, size)

    fun getDetail(userId: Long, bunchId: Long, photoId: Long): PhotoDetailResponse =
        photoQuery.getDetail(userId, bunchId, photoId)

    /**
     * Deletes the photos a member picked in the photo box. The whole selection succeeds or fails together:
     * one photo the caller may not delete rejects the request before anything is removed.
     */
    @Transactional
    fun deletePhotos(userId: Long, bunchId: Long, photoIds: List<Long>): PhotoDeleteResponse {
        val selection = lockSelection(userId, bunchId, photoIds)
        val ownPhotoIds = requireManageable(selection, userId)

        var deleted = 0
        var uploaderRemoved = 0
        selection.photos.forEach { photo ->
            if (photo.id !in ownPhotoIds) {
                if (deletePhoto(bunchId, photo.id)) deleted++
                return@forEach
            }
            val result = removeUploader(bunchId, photo.id, userId)
            if (result.photoDeleted) deleted++ else if (result.uploaderRemoved) uploaderRemoved++
        }
        return PhotoDeleteResponse(deleted, uploaderRemoved)
    }

    @Transactional
    fun removeUploader(
        bunchId: Long,
        photoId: Long,
        memberId: Long
    ): PhotoUploaderRemovalResult =
        removeUploader(bunchId, photoId, memberId, PhotoFinalDeletionCallback.NONE)

    /**
     * Removes one uploader. The callback runs immediately before the final Photo delete,
     * in this transaction, so a future bundle owner can remove draft references first.
     */
    @Transactional
    fun removeUploader(
        bunchId: Long,
        photoId: Long,
        memberId: Long,
        finalDeletionCallback: PhotoFinalDeletionCallback
    ): PhotoUploaderRemovalResult {
        lockBunch(bunchId)
        val photo = photos.findAllLockedByIdInOrderByIdAsc(listOf(photoId)).singleOrNull()
            ?: return PhotoUploaderRemovalResult(photoId, uploaderRemoved = false, photoDeleted = false)

        if (photo.bunch.id != bunchId) fail(ErrorCode.FORBIDDEN)

        return removeLockedUploader(photo, memberId, finalDeletionCallback)
    }

    /**
     * Removes every uploader row for one member while keeping the bunch and all photo locks
     * in the contract's order. The caller owns the surrounding membership transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun removeAllUploaders(
        bunchId: Long,
        memberId: Long
    ): List<PhotoUploaderRemovalResult> {
        lockBunch(bunchId)
        return photos
            .findAllLockedByBunchIdAndUploaderMemberIdOrderByIdAsc(bunchId, memberId)
            .map { removeLockedUploader(it, memberId, PhotoFinalDeletionCallback.NONE) }
    }

    private fun removeLockedUploader(
        photo: Photo,
        memberId: Long,
        finalDeletionCallback: PhotoFinalDeletionCallback
    ): PhotoUploaderRemovalResult {
        val rows = uploaders.findAllLockedByPhotoIdOrderByIdAsc(photo.id)
        val target = rows.firstOrNull { it.member.id == memberId }
            ?: return PhotoUploaderRemovalResult(photo.id, uploaderRemoved = false, photoDeleted = false)

        uploaders.delete(target)
        announceChange(photo.bunch.id, photo.capturedDate)
        if (rows.size > 1) {
            return PhotoUploaderRemovalResult(photo.id, uploaderRemoved = true, photoDeleted = false)
        }

        deleteLocked(photo, finalDeletionCallback)
        return PhotoUploaderRemovalResult(photo.id, uploaderRemoved = true, photoDeleted = true)
    }

    /**
     * Deletes the photo together with every uploader, as an administrator does with a photo they did not upload.
     * Returns false when the photo no longer exists, so a repeated request changes nothing.
     */
    @Transactional
    fun deletePhoto(bunchId: Long, photoId: Long): Boolean {
        lockBunch(bunchId)
        val photo = photos.findAllLockedByIdInOrderByIdAsc(listOf(photoId)).singleOrNull() ?: return false

        if (photo.bunch.id != bunchId) fail(ErrorCode.FORBIDDEN)

        uploaders.deleteAll(uploaders.findAllLockedByPhotoIdOrderByIdAsc(photoId))
        uploaders.flush()
        announceChange(bunchId, photo.capturedDate)
        deleteLocked(photo, PhotoFinalDeletionCallback.NONE)
        return true
    }

    private fun deleteLocked(photo: Photo, finalDeletionCallback: PhotoFinalDeletionCallback) {
        deletionCallbacks.orderedStream().forEach { it.beforePhotoDelete(photo.id) }
        finalDeletionCallback.beforePhotoDelete(photo.id)
        val assetId = photo.imageAsset.id
        photos.delete(photo)
        photos.flush()
        imageAssets.releaseAfterCommit(assetId)
    }

    /**
     * Sets the capture date of the photos a member picked, or clears it (3.4.1, 3.4.2). The whole selection succeeds
     * or fails together. The time of a photo stays: only the date changes, and the source becomes the user.
     */
    @Transactional
    fun changeDate(userId: Long, bunchId: Long, request: PhotoDateChangeRequest): PhotoDateChangeResponse {
        val newDate = request.capturedDate
        // Exactly one of the two, so a request that leaves both out cannot clear a date by accident.
        if ((newDate != null) == request.clearDate) fail(ErrorCode.INVALID_INPUT)
        if (newDate != null && newDate.isAfter(PhotoUploadLimits.today(Instant.now()))) fail(ErrorCode.INVALID_INPUT)

        val selection = lockSelection(userId, bunchId, request.photoIds)
        requireManageable(selection, userId)
        // Only a date the user set can be taken back. A shooting date or a time is never cleared by a request.
        if (newDate == null && selection.photos.any { it.dateSource != DateSource.USER || it.capturedTime != null }) {
            fail(ErrorCode.INVALID_INPUT)
        }

        val ids = selection.photos.map { it.id }
        // Read before the update: the dates the photos leave are the dates whose recommendations must be recalculated.
        val leftDates = selection.photos.mapNotNull { it.capturedDate }.toSet()
        if (newDate == null) photos.clearCapturedDate(ids) else photos.setCapturedDate(ids, newDate, UUID.randomUUID())
        (leftDates + listOfNotNull(newDate)).forEach { announceChange(bunchId, it) }
        return PhotoDateChangeResponse(ids.size)
    }

    /** Returns true only when this call moved the photo from PENDING to READY. */
    @Transactional
    fun markReady(photoId: Long): Boolean = transition(photoId, ProcessingStatus.READY)

    /** Returns true only when this call moved the photo from PENDING to FAILED. */
    @Transactional
    fun markFailed(photoId: Long): Boolean = transition(photoId, ProcessingStatus.FAILED)

    // READY and FAILED are final. A repeated call, or a photo deleted meanwhile, changes nothing.
    private fun transition(photoId: Long, to: ProcessingStatus): Boolean =
        photos.transitionStatus(photoId, ProcessingStatus.PENDING, to) == 1

    private fun lockBunch(bunchId: Long) =
        bunches.findLocked(bunchId) ?: fail(ErrorCode.RESOURCE_NOT_FOUND)

    private class LockedSelection(val photos: List<Photo>, val administrator: Boolean)

    private fun lockSelection(userId: Long, bunchId: Long, photoIds: List<Long>): LockedSelection {
        if (photoIds.isEmpty() || photoIds.size > MAX_PHOTOS_PER_REQUEST) fail(ErrorCode.INVALID_INPUT)
        if (photoIds.any { it <= 0L } || photoIds.distinct().size != photoIds.size) fail(ErrorCode.INVALID_INPUT)

        members.findById(userId).orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }.requireCompleted()
        // Bunch first, then photos in ascending ID order: the same order every other photo write uses.
        lockBunch(bunchId)
        val membership = memberships.findByMemberIdAndBunchIdAndStatus(userId, bunchId) ?: fail(ErrorCode.FORBIDDEN)

        val found = photos.findAllLockedByIdInOrderByIdAsc(photoIds)
        if (found.any { it.bunch.id != bunchId || it.processingStatus != ProcessingStatus.READY }) {
            fail(ErrorCode.INVALID_INPUT)
        }
        val foundIds = found.map { it.id }.toSet()
        val gone = photoIds.filter { it !in foundIds }
        if (gone.isNotEmpty()) {
            throw BusinessException(ErrorCode.PHOTO_SELECTION_CHANGED, mapOf("missingPhotoIds" to gone))
        }
        return LockedSelection(found, isAdministrator(membership.role))
    }

    private fun requireManageable(selection: LockedSelection, userId: Long): Set<Long> {
        val uploadedByCaller = photos.findUploaderIdsByPhotoIds(selection.photos.map { it.id })
            .filter { it.memberId == userId }
            .map { it.photoId }
            .toSet()
        if (!selection.administrator && uploadedByCaller.size != selection.photos.size) fail(ErrorCode.FORBIDDEN)
        return uploadedByCaller
    }

    private fun announceChange(bunchId: Long, date: LocalDate?) {
        if (date == null) {
            events.publishEvent(UndatedPhotoChangedEvent(bunchId))
        } else {
            events.publishEvent(PhotoChangedEvent(bunchId, date, photoAdded = false))
        }
    }

    // The main administrator and a co-administrator have the same photo rights (5.6.2, 3.3.5, 3.4.1).
    private fun isAdministrator(role: MembershipRole) =
        role == MembershipRole.OWNER || role == MembershipRole.CO_OWNER

    private fun fail(errorCode: ErrorCode): Nothing = throw BusinessException(errorCode)

    companion object {
        const val DEFAULT_SIZE = PhotoSelectionSupport.DEFAULT_SIZE
        const val MAX_SIZE = PhotoSelectionSupport.MAX_SIZE
        const val MAX_PHOTOS_PER_REQUEST = PhotoSelectionSupport.MAX_PHOTOS_PER_REQUEST
    }
}
