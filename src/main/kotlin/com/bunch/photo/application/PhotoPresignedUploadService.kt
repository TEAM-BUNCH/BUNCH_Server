package com.bunch.photo.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bunch.domain.BunchRepository
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageObjectKeys
import com.bunch.global.image.PhotoImageStorage
import com.bunch.global.job.AsyncJobService
import com.bunch.member.domain.MemberRepository
import com.bunch.photo.api.dto.PhotoPresignBatchItemRequest
import com.bunch.photo.api.dto.PhotoPresignBatchItemResponse
import com.bunch.photo.api.dto.PhotoPresignBatchRequest
import com.bunch.photo.api.dto.PhotoPresignBatchResponse
import com.bunch.photo.api.dto.PhotoPresignResponse
import com.bunch.photo.api.dto.PhotoUploadMetadataValidator
import com.bunch.photo.api.dto.PhotoUploadStatusListResponse
import com.bunch.photo.api.dto.PhotoUploadStatusResponse
import com.bunch.photo.domain.Photo
import com.bunch.photo.domain.PhotoUploadKind
import com.bunch.photo.domain.PhotoUploadSession
import com.bunch.photo.domain.PhotoUploadSessionRepository
import com.bunch.photo.domain.PhotoUploadSessionStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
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

    fun presignBatch(
        memberId: Long,
        bunchId: Long,
        request: PhotoPresignBatchRequest
    ): PhotoPresignBatchResponse {
        if (request.photos.isEmpty() || request.photos.size > PhotoUploadLimits.MAX_PHOTOS_PER_BATCH) {
            fail(ErrorCode.INVALID_INPUT)
        }
        val clientKeys = request.photos.map { it.clientKey }
        if (clientKeys.any { !PhotoUploadSession.isValidClientKey(it) } ||
            clientKeys.distinct().size != clientKeys.size
        ) {
            fail(ErrorCode.INVALID_INPUT)
        }

        val now = clock.instant()
        return photoUpload.withBatchUploadLock(memberId, bunchId, request.uploadBatchId, now) { access ->
            val existingBatchSessions = sessions.findAllByBunchIdAndMemberIdAndUploadBatchIdOrderByCreatedAtDesc(
                bunchId,
                memberId,
                request.uploadBatchId
            )
            val processingBunch = sessions.countByBunchIdAndStatus(bunchId, PhotoUploadSessionStatus.PROCESSING)
            val processingDaily = sessions.countByMemberIdAndBunchIdAndStatusAndCreatedAtGreaterThanEqual(
                memberId,
                bunchId,
                PhotoUploadSessionStatus.PROCESSING,
                PhotoUploadLimits.startOfUploadDay(now)
            )
            val activeBatch = sessions.countActiveForBatch(memberId, request.uploadBatchId, now)

            var usedBunch = access.committedBunchPhotos + processingBunch
            var usedDaily = access.committedDailyUploaders + processingDaily
            var usedBatch = access.committedBatchUploaders + activeBatch
            val claimedSessionIds = HashSet<UUID>()

            val results = request.photos.map { item ->
                val command = try {
                    validateBatchItem(item, request.uploadBatchId, bunchId, memberId, access)
                } catch (ex: BusinessException) {
                    return@map failedBatchItem(item.clientKey, ex.errorCode)
                }

                val reusable = findReusableSession(
                    existingBatchSessions = existingBatchSessions,
                    claimedSessionIds = claimedSessionIds,
                    item = item,
                    access = access
                )
                if (reusable != null) {
                    when (reusable.status) {
                        PhotoUploadSessionStatus.READY -> {
                            claimedSessionIds += reusable.id
                            return@map PhotoPresignBatchItemResponse(
                                clientKey = item.clientKey,
                                status = PhotoUploadSessionStatus.READY,
                                uploadId = reusable.id,
                                photoId = reusable.photoId,
                                result = reusable.uploadResult
                            )
                        }

                        PhotoUploadSessionStatus.PROCESSING -> {
                            claimedSessionIds += reusable.id
                            return@map PhotoPresignBatchItemResponse(
                                clientKey = item.clientKey,
                                status = PhotoUploadSessionStatus.PROCESSING,
                                uploadId = reusable.id
                            )
                        }

                        PhotoUploadSessionStatus.PRESIGNED -> {
                            val unexpired = reusable.expiresAt.isAfter(now)
                            val limitError = if (unexpired) {
                                checkBunchAndDailyLimit(usedBunch, usedDaily)
                            } else {
                                checkNewPhotoLimit(usedBunch, usedDaily, usedBatch)
                            }
                            if (limitError != null) {
                                return@map failedBatchItem(item.clientKey, limitError)
                            }
                            val presigned = try {
                                storage.signStagingPut(
                                    key = reusable.stagingObjectKey,
                                    contentLength = reusable.contentLength,
                                    sha256Hex = reusable.expectedFileHash,
                                    expiresIn = PhotoImageStorage.BATCH_PUT_EXPIRATION
                                )
                            } catch (ex: BusinessException) {
                                return@map failedBatchItem(item.clientKey, ex.errorCode)
                            }
                            reusable.refreshExpiration(presigned.expiresAt, now)
                            if (reusable.clientKey == null) {
                                reusable.clientKey = item.clientKey
                            }
                            claimedSessionIds += reusable.id
                            usedBunch += 1
                            usedDaily += 1
                            if (!unexpired) {
                                usedBatch += 1
                            }
                            return@map PhotoPresignBatchItemResponse(
                                clientKey = item.clientKey,
                                status = PhotoUploadSessionStatus.PRESIGNED,
                                uploadId = reusable.id,
                                presignedUrl = presigned.url,
                                headers = presigned.headers,
                                expiresAt = presigned.expiresAt
                            )
                        }

                        PhotoUploadSessionStatus.FAILED -> Unit
                    }
                }

                if (item.fileHash != null) {
                    val existingPhoto = access.findPhotoByFileHash(item.fileHash)
                    if (existingPhoto != null) {
                        return@map when (
                            val outcome = access.joinExistingPhoto(command, existingPhoto) {
                                checkMemberLimit(usedDaily, usedBatch)
                            }
                        ) {
                            is PhotoUploadService.BatchJoinOutcome.AlreadyUploaded ->
                                PhotoPresignBatchItemResponse(
                                    clientKey = item.clientKey,
                                    status = PhotoUploadSessionStatus.READY,
                                    photoId = outcome.photoId,
                                    result = PhotoUploadKind.ALREADY_UPLOADED
                                )

                            is PhotoUploadService.BatchJoinOutcome.Merged -> {
                                usedDaily += 1
                                usedBatch += 1
                                PhotoPresignBatchItemResponse(
                                    clientKey = item.clientKey,
                                    status = PhotoUploadSessionStatus.READY,
                                    photoId = outcome.photoId,
                                    result = PhotoUploadKind.MERGED
                                )
                            }

                            is PhotoUploadService.BatchJoinOutcome.Rejected ->
                                failedBatchItem(item.clientKey, outcome.errorCode)
                        }
                    }
                }

                checkNewPhotoLimit(usedBunch, usedDaily, usedBatch)?.let { limitError ->
                    return@map failedBatchItem(item.clientKey, limitError)
                }

                val uploadId = UUID.randomUUID()
                val stagingKey = ImageObjectKeys.stagingPhoto(uploadId)
                val presigned = try {
                    storage.signStagingPut(
                        key = stagingKey,
                        contentLength = item.contentLength,
                        sha256Hex = item.fileHash,
                        expiresIn = PhotoImageStorage.BATCH_PUT_EXPIRATION
                    )
                } catch (ex: BusinessException) {
                    return@map failedBatchItem(item.clientKey, ex.errorCode)
                }

                sessions.save(
                    PhotoUploadSession(
                        id = uploadId,
                        bunchId = command.bunchId,
                        memberId = command.memberId,
                        stagingObjectKey = stagingKey,
                        contentType = MediaType.IMAGE_JPEG_VALUE,
                        contentLength = item.contentLength,
                        expectedFileHash = item.fileHash,
                        uploadBatchId = command.uploadBatchId,
                        clientKey = item.clientKey,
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
                usedBunch += 1
                usedDaily += 1
                usedBatch += 1

                PhotoPresignBatchItemResponse(
                    clientKey = item.clientKey,
                    status = PhotoUploadSessionStatus.PRESIGNED,
                    uploadId = uploadId,
                    presignedUrl = presigned.url,
                    headers = presigned.headers,
                    expiresAt = presigned.expiresAt
                )
            }

            PhotoPresignBatchResponse(results)
        }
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

        verifyStagedObject(session)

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

    fun completeBatch(memberId: Long, bunchId: Long, uploadIds: List<UUID>): PhotoUploadStatusListResponse {
        requireActiveMember(memberId, bunchId)
        if (uploadIds.isEmpty() || uploadIds.size > PhotoUploadLimits.MAX_PHOTOS_PER_BATCH) {
            fail(ErrorCode.INVALID_INPUT)
        }
        val distinctIds = uploadIds.distinct()
        val byId = sessions.findAllByIdInAndBunchIdAndMemberId(distinctIds, bunchId, memberId)
            .associateBy { it.id }

        val now = clock.instant()
        val results = LinkedHashMap<UUID, PhotoUploadStatusResponse>(distinctIds.size)
        val verifiedIds = mutableListOf<UUID>()

        distinctIds.forEach { id ->
            val session = byId[id]
            when {
                session == null -> {
                    results[id] = PhotoUploadStatusResponse(
                        uploadId = id,
                        status = PhotoUploadSessionStatus.FAILED,
                        errorCode = ErrorCode.RESOURCE_NOT_FOUND.code
                    )
                }

                session.status != PhotoUploadSessionStatus.PRESIGNED -> {
                    results[id] = toStatusResponse(session)
                }

                now.isAfter(session.expiresAt) -> {
                    results[id] = PhotoUploadStatusResponse(
                        uploadId = id,
                        status = PhotoUploadSessionStatus.FAILED,
                        errorCode = ErrorCode.INVALID_INPUT.code
                    )
                }

                else -> {
                    try {
                        verifyStagedObject(session)
                        verifiedIds += id
                    } catch (ex: BusinessException) {
                        results[id] = PhotoUploadStatusResponse(
                            uploadId = id,
                            status = PhotoUploadSessionStatus.FAILED,
                            errorCode = ex.errorCode.code
                        )
                    }
                }
            }
        }

        if (verifiedIds.isNotEmpty()) {
            transaction.execute {
                val transitionTime = clock.instant()
                verifiedIds.forEach { id ->
                    if (sessions.transitionToProcessing(id, transitionTime) == 1) {
                        asyncJobs.enqueue(PhotoUploadAsyncJobHandler.JOB_TYPE, id.toString())
                    }
                }
                val updatedById = sessions.findAllByIdInAndBunchIdAndMemberId(verifiedIds, bunchId, memberId)
                    .associateBy { it.id }
                verifiedIds.forEach { id ->
                    results[id] = updatedById[id]?.let(::toStatusResponse)
                        ?: PhotoUploadStatusResponse(
                            uploadId = id,
                            status = PhotoUploadSessionStatus.FAILED,
                            errorCode = ErrorCode.RESOURCE_NOT_FOUND.code
                        )
                }
            }
        }

        return PhotoUploadStatusListResponse(distinctIds.map { results.getValue(it) })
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

    private fun verifyStagedObject(session: PhotoUploadSession) {
        val head = storage.headStaging(session.stagingObjectKey) ?: fail(ErrorCode.INVALID_INPUT)
        if (head.contentLength != session.contentLength) fail(ErrorCode.INVALID_INPUT)
        if (head.contentType != null && !head.contentType.equals(session.contentType, ignoreCase = true)) {
            fail(ErrorCode.INVALID_INPUT)
        }
    }

    private fun validateBatchItem(
        item: PhotoPresignBatchItemRequest,
        uploadBatchId: UUID,
        bunchId: Long,
        memberId: Long,
        access: PhotoUploadService.BatchUploadAccess
    ): PhotoUploadCommand {
        if (!item.contentType.equals(MediaType.IMAGE_JPEG_VALUE, ignoreCase = true)) fail(ErrorCode.INVALID_INPUT)
        if (item.contentLength !in 1..PhotoImageStorage.MAX_BYTES.toLong()) fail(ErrorCode.INVALID_INPUT)
        if (item.fileHash != null && !Photo.isSha256Hex(item.fileHash)) fail(ErrorCode.INVALID_INPUT)

        val metadata = PhotoUploadMetadataValidator.validate(item.toMetadataInput(uploadBatchId))
        val command = PhotoUploadCommand(
            bunchId = bunchId,
            memberId = memberId,
            uploadBatchId = metadata.uploadBatchId,
            capturedDate = metadata.capturedDate,
            capturedTime = metadata.capturedTime,
            originalFileHash = metadata.originalFileHash,
            capturedUtcOffset = metadata.capturedUtcOffset,
            sourceType = metadata.sourceType,
            capturedMillis = metadata.capturedMillis,
            deviceModel = metadata.deviceModel
        )
        access.validateCommand(command)
        return command
    }

    private fun findReusableSession(
        existingBatchSessions: List<PhotoUploadSession>,
        claimedSessionIds: Set<UUID>,
        item: PhotoPresignBatchItemRequest,
        access: PhotoUploadService.BatchUploadAccess
    ): PhotoUploadSession? = existingBatchSessions
        .asSequence()
        .filter { session ->
            session.id !in claimedSessionIds &&
                session.status != PhotoUploadSessionStatus.FAILED &&
                (
                    session.status != PhotoUploadSessionStatus.READY ||
                        (session.photoId != null && access.isPhotoUploadedByMember(session.photoId!!))
                    ) &&
                session.contentLength == item.contentLength &&
                if (item.fileHash != null) {
                    session.expectedFileHash == item.fileHash
                } else {
                    session.expectedFileHash == null &&
                        session.clientKey == item.clientKey &&
                        session.originalFileHash == item.originalFileHash
                }
        }
        .maxWithOrNull(
            compareBy<PhotoUploadSession>(
                { it.clientKey == item.clientKey },
                { statusPriority(it.status) },
                { it.createdAt }
            )
        )

    private fun statusPriority(status: PhotoUploadSessionStatus): Int =
        when (status) {
            PhotoUploadSessionStatus.READY -> 3
            PhotoUploadSessionStatus.PROCESSING -> 2
            PhotoUploadSessionStatus.PRESIGNED -> 1
            PhotoUploadSessionStatus.FAILED -> 0
        }

    private fun checkNewPhotoLimit(
        usedBunch: Long,
        usedDaily: Long,
        usedBatch: Long
    ): ErrorCode? = checkBunchAndDailyLimit(usedBunch, usedDaily) ?: checkBatchLimit(usedBatch)

    private fun checkBunchAndDailyLimit(
        usedBunch: Long,
        usedDaily: Long
    ): ErrorCode? = when {
        usedBunch >= PhotoUploadLimits.MAX_PHOTOS_PER_BUNCH -> ErrorCode.PHOTO_BUNCH_LIMIT_EXCEEDED
        usedDaily >= PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY -> ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED
        else -> null
    }

    private fun checkMemberLimit(
        usedDaily: Long,
        usedBatch: Long
    ): ErrorCode? = when {
        usedDaily >= PhotoUploadLimits.MAX_PHOTOS_PER_MEMBER_PER_BUNCH_PER_DAY -> ErrorCode.PHOTO_DAILY_LIMIT_EXCEEDED
        else -> checkBatchLimit(usedBatch)
    }

    private fun checkBatchLimit(usedBatch: Long): ErrorCode? =
        if (usedBatch >= PhotoUploadLimits.MAX_PHOTOS_PER_BATCH) ErrorCode.PHOTO_BATCH_LIMIT_EXCEEDED else null

    private fun failedBatchItem(clientKey: String, errorCode: ErrorCode) =
        PhotoPresignBatchItemResponse(
            clientKey = clientKey,
            status = PhotoUploadSessionStatus.FAILED,
            errorCode = errorCode.code
        )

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
