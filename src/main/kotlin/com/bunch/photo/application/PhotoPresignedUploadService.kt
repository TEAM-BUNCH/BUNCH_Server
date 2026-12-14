package com.bunch.photo.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageObjectKeys
import com.bunch.global.image.PhotoImageStorage
import com.bunch.global.job.AsyncJobService
import com.bunch.member.domain.MemberRepository
import com.bunch.photo.api.dto.PhotoPresignResponse
import com.bunch.photo.api.dto.PhotoUploadStatusListResponse
import com.bunch.photo.api.dto.PhotoUploadStatusResponse
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoUploadSession
import com.bunch.photo.domain.PhotoUploadSessionRepository
import com.bunch.photo.domain.PhotoUploadSessionStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID

/**
 * Coordinates direct-to-R2 presigned photo uploads: preflight deduplication, staging URL issuance,
 * upload completion handoff to [AsyncJobService], and upload status queries.
 */
@Service
class PhotoPresignedUploadService(
    private val members: MemberRepository,
    private val memberships: BunchMembershipRepository,
    private val bunches: BunchRepository,
    private val sessions: PhotoUploadSessionRepository,
    private val photoUpload: PhotoUploadService,
    private val storage: PhotoImageStorage,
    private val asyncJobs: AsyncJobService,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock = Clock.systemUTC()
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun presign(
        command: PhotoUploadCommand,
        contentType: String,
        contentLength: Long,
        fileHash: String?
    ): PhotoPresignResponse {
        if (!contentType.equals(MediaType.IMAGE_JPEG_VALUE, ignoreCase = true)) fail(ErrorCode.INVALID_INPUT)
        if (contentLength !in 1..PhotoImageStorage.MAX_BYTES.toLong()) fail(ErrorCode.INVALID_INPUT)
        if (fileHash != null && !Photo.isSha256Hex(fileHash)) fail(ErrorCode.INVALID_INPUT)

        val joined = photoUpload.precheckAndTryJoinByFileHash(command, fileHash)
        if (joined != null) {
            return PhotoPresignResponse(
                status = PhotoUploadSessionStatus.READY,
                photoId = joined.photoId,
                result = joined.kind
            )
        }

        val uploadId = UUID.randomUUID()
        val stagingKey = ImageObjectKeys.stagingPhoto(uploadId)
        val presigned = storage.signStagingPut(stagingKey, contentLength, fileHash)
        val now = clock.instant()
        sessions.save(
            PhotoUploadSession(
                id = uploadId,
                bunchId = command.bunchId,
                memberId = command.memberId,
                stagingObjectKey = stagingKey,
                contentType = MediaType.IMAGE_JPEG_VALUE,
                contentLength = contentLength,
                expectedFileHash = fileHash,
                uploadBatchId = command.uploadBatchId,
                capturedDate = command.capturedDate,
                capturedTime = command.capturedTime,
                capturedMillis = command.capturedMillis,
                capturedUtcOffset = command.capturedUtcOffset,
                originalFileHash = command.originalFileHash,
                sourceType = command.sourceType,
                deviceModel = command.deviceModel,
                status = PhotoUploadSessionStatus.PRESIGNED,
                expiresAt = presigned.expiresAt,
                createdAt = now,
                updatedAt = now
            )
        )
        return PhotoPresignResponse(
            status = PhotoUploadSessionStatus.PRESIGNED,
            uploadId = uploadId,
            presignedUrl = presigned.url,
            headers = presigned.headers,
            expiresAt = presigned.expiresAt
        )
    }

    fun complete(memberId: Long, bunchId: Long, uploadId: UUID): PhotoUploadStatusResponse {
        requireActiveMember(memberId, bunchId)
        val session = sessions.findByIdAndBunchIdAndMemberId(uploadId, bunchId, memberId)
            ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        if (session.status != PhotoUploadSessionStatus.PRESIGNED) {
            return toStatusResponse(session)
        }
        val now = clock.instant()
        if (now.isAfter(session.expiresAt)) fail(ErrorCode.INVALID_INPUT)

        val head = storage.headStaging(session.stagingObjectKey) ?: fail(ErrorCode.INVALID_INPUT)
        if (head.contentLength != session.contentLength) fail(ErrorCode.INVALID_INPUT)
        if (head.contentType != null && !head.contentType.equals(session.contentType, ignoreCase = true)) {
            fail(ErrorCode.INVALID_INPUT)
        }

        return transaction.execute {
            val updated = sessions.transitionToProcessing(uploadId, clock.instant())
            if (updated == 1) {
                asyncJobs.enqueue(PhotoUploadAsyncJobHandler.JOB_TYPE, uploadId.toString())
            }
            val current = sessions.findByIdAndBunchIdAndMemberId(uploadId, bunchId, memberId)
                ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
            toStatusResponse(current)
        }!!
    }

    @Transactional(readOnly = true)
    fun getStatus(memberId: Long, bunchId: Long, uploadId: UUID): PhotoUploadStatusResponse {
        requireActiveMember(memberId, bunchId)
        val session = sessions.findByIdAndBunchIdAndMemberId(uploadId, bunchId, memberId)
            ?: fail(ErrorCode.RESOURCE_NOT_FOUND)
        return toStatusResponse(session)
    }

    @Transactional(readOnly = true)
    fun getStatuses(memberId: Long, bunchId: Long, uploadIds: List<UUID>): PhotoUploadStatusListResponse {
        requireActiveMember(memberId, bunchId)
        if (uploadIds.isEmpty() || uploadIds.size > PhotoUploadLimits.MAX_PHOTOS_PER_BATCH) {
            fail(ErrorCode.INVALID_INPUT)
        }
        val distinctIds = uploadIds.distinct()
        val byId = sessions.findAllByIdInAndBunchIdAndMemberId(distinctIds, bunchId, memberId)
            .associateBy { it.id }
        return PhotoUploadStatusListResponse(distinctIds.mapNotNull { byId[it]?.let(::toStatusResponse) })
    }

    private fun requireActiveMember(memberId: Long, bunchId: Long) {
        members.findById(memberId).orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }.requireCompleted()
        if (!bunches.existsById(bunchId)) fail(ErrorCode.RESOURCE_NOT_FOUND)
        if (memberships.findByMemberIdAndBunchIdAndStatus(memberId, bunchId) == null) fail(ErrorCode.FORBIDDEN)
    }

    private fun toStatusResponse(session: PhotoUploadSession) = PhotoUploadStatusResponse(
        uploadId = session.id,
        status = session.status,
        photoId = session.photoId,
        result = session.uploadResult,
        errorCode = session.errorCode
    )

    private fun fail(errorCode: ErrorCode): Nothing = throw BusinessException(errorCode)
}
