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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore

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
    private val headSlots = Semaphore(6, true)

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

        val now = clock.instant()
        val parsed = request.photos.map { parseBatchItem(it, request.uploadBatchId, bunchId, memberId) }
        val decisions = photoUpload.precheckAndTryJoinBatch(
            memberId = memberId,
            bunchId = bunchId,
            uploadBatchId = request.uploadBatchId,
            now = now,
            items = parsed
        )

        val toSave = mutableListOf<PhotoUploadSession>()
        val results = request.photos.indices.map { index ->
            val item = request.photos[index]
            when (val decision = decisions[index]) {
                is PhotoUploadService.BatchPrecheckDecision.Failed -> PhotoPresignBatchItemResponse(
                    clientKey = item.clientKey,
                    status = PhotoUploadSessionStatus.FAILED,
                    errorCode = decision.errorCode.code
                )

                is PhotoUploadService.BatchPrecheckDecision.Ready -> PhotoPresignBatchItemResponse(
                    clientKey = item.clientKey,
                    status = PhotoUploadSessionStatus.READY,
                    photoId = decision.photoId,
                    result = decision.kind
                )

                PhotoUploadService.BatchPrecheckDecision.Presign -> {
                    val command = parsed[index]!!.command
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
                        return@map PhotoPresignBatchItemResponse(
                            clientKey = item.clientKey,
                            status = PhotoUploadSessionStatus.FAILED,
                            errorCode = ex.errorCode.code
                        )
                    }
                    toSave += PhotoUploadSession(
                        id = uploadId,
                        bunchId = command.bunchId,
                        memberId = command.memberId,
                        stagingObjectKey = stagingKey,
                        contentType = MediaType.IMAGE_JPEG_VALUE,
                        contentLength = item.contentLength,
                        expectedFileHash = item.fileHash,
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
                    PhotoPresignBatchItemResponse(
                        clientKey = item.clientKey,
                        status = PhotoUploadSessionStatus.PRESIGNED,
                        uploadId = uploadId,
                        presignedUrl = presigned.url,
                        headers = presigned.headers,
                        expiresAt = presigned.expiresAt
                    )
                }
            }
        }
        if (toSave.isNotEmpty()) {
            sessions.saveAll(toSave)
        }
        return PhotoPresignBatchResponse(results)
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
        val checks = linkedMapOf<UUID, CompletableFuture<BusinessException?>>()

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

                else -> checks[id] = checkStagingAsync(session)
            }
        }

        // Collect results on the request thread in input order, before opening the write transaction.
        val verifiedIds = checks.mapNotNull { (id, check) ->
            val error = check.join() ?: return@mapNotNull id
            results[id] = PhotoUploadStatusResponse(
                uploadId = id,
                status = PhotoUploadSessionStatus.FAILED,
                errorCode = error.errorCode.code
            )
            null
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

    private fun checkStagingAsync(session: PhotoUploadSession): CompletableFuture<BusinessException?> =
        CompletableFuture.supplyAsync({
            headSlots.acquire()
            try {
                verifyStagedObject(session)
                null
            } catch (ex: BusinessException) {
                ex
            } finally {
                headSlots.release()
            }
        }, { task -> Thread.startVirtualThread(task) })

    private fun verifyStagedObject(session: PhotoUploadSession) {
        val head = storage.headStaging(session.stagingObjectKey) ?: fail(ErrorCode.INVALID_INPUT)
        if (head.contentLength != session.contentLength) fail(ErrorCode.INVALID_INPUT)
        if (head.contentType != null && !head.contentType.equals(session.contentType, ignoreCase = true)) {
            fail(ErrorCode.INVALID_INPUT)
        }
    }

    private fun parseBatchItem(
        item: PhotoPresignBatchItemRequest,
        uploadBatchId: UUID,
        bunchId: Long,
        memberId: Long
    ): PhotoUploadService.BatchPrecheckItem? {
        if (!item.contentType.equals(MediaType.IMAGE_JPEG_VALUE, ignoreCase = true)) return null
        if (item.contentLength !in 1..PhotoImageStorage.MAX_BYTES.toLong()) return null
        if (item.fileHash != null && !Photo.isSha256Hex(item.fileHash)) return null
        val metadata = try {
            PhotoUploadMetadataValidator.validate(item.toMetadataInput(uploadBatchId))
        } catch (_: BusinessException) {
            return null
        }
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
        return PhotoUploadService.BatchPrecheckItem(command, item.fileHash)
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
