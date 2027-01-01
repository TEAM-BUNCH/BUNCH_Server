package com.bunch.photo.application

import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUploadLimiter
import com.bunch.global.image.PhotoImageStorage
import com.bunch.global.image.PhotoUploadMetrics
import com.bunch.global.job.AsyncJobHandler
import com.bunch.photo.domain.PhotoUploadSession
import com.bunch.photo.domain.PhotoUploadSessionRepository
import com.bunch.photo.domain.PhotoUploadSessionStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID

/**
 * Processes staged R2 photo uploads asynchronously: validates bytes, runs duplicate/quality/fingerprint
 * analysis, stores WebP derivatives, updates session state, and deletes the temporary staging object.
 */
@Component
class PhotoUploadAsyncJobHandler(
    private val sessions: PhotoUploadSessionRepository,
    private val storage: PhotoImageStorage,
    private val photoUpload: PhotoUploadService,
    private val metrics: PhotoUploadMetrics,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock = Clock.systemUTC()
) : AsyncJobHandler {
    private val transactions = TransactionTemplate(transactionManager)

    override val jobType: String = JOB_TYPE

    override fun handle(targetKey: String, lockAttempt: () -> Boolean) {
        val uploadId = parseUploadId(targetKey) ?: return
        val session = transactions.execute { sessions.findById(uploadId).orElse(null) } ?: return
        if (session.status != PhotoUploadSessionStatus.PROCESSING) return

        metrics.processing { process(session, lockAttempt) }
    }

    private fun process(session: PhotoUploadSession, lockAttempt: () -> Boolean) {
        val uploadId = session.id
        val command = toCommand(session)
        val result = try {
            if (session.contentLength !in 1..PhotoImageStorage.MAX_BYTES.toLong()) {
                throw BusinessException(ErrorCode.INVALID_INPUT)
            }
            val length = session.contentLength.toInt()
            ImageUploadLimiter.withPermit(length) {
                val bytes = metrics.r2Read { storage.readStaging(session.stagingObjectKey, length) }
                    ?: throw BusinessException(ErrorCode.INVALID_INPUT)
                if (session.expectedFileHash != null && Sha256.hex(bytes) != session.expectedFileHash) {
                    throw BusinessException(ErrorCode.INVALID_INPUT)
                }
                val image = storage.inspectBytes(bytes, session.contentType)
                photoUpload.upload(command, image)
            }
        } catch (ex: BusinessException) {
            if (ex.errorCode == ErrorCode.PHOTO_IMAGE_STORAGE_FAILED) throw ex
            markFailedAndDeleteStaging(uploadId, session.stagingObjectKey, ex.errorCode.code, lockAttempt)
            return
        }

        val processingAt = session.updatedAt
        val readyAt = transactions.execute {
            if (!lockAttempt()) return@execute null
            val current = sessions.findById(uploadId).orElse(null) ?: return@execute null
            if (current.status != PhotoUploadSessionStatus.PROCESSING) return@execute null
            val now = clock.instant()
            current.markReady(result.photoId, result.kind, now)
            now
        }
        if (readyAt == null) return
        metrics.recordReady(session.createdAt, processingAt, readyAt)
        deleteStaging(session.stagingObjectKey)
    }

    override fun onFinalFailure(targetKey: String, errorCode: String) {
        val uploadId = parseUploadId(targetKey) ?: return
        val session = transactions.execute { sessions.findById(uploadId).orElse(null) } ?: return
        if (session.status != PhotoUploadSessionStatus.PROCESSING) return
        val mappedCode = if (errorCode == ErrorCode.PHOTO_IMAGE_STORAGE_FAILED.code) {
            errorCode
        } else {
            ErrorCode.PHOTO_IMAGE_STORAGE_FAILED.code
        }
        markFailedAndDeleteStaging(uploadId, session.stagingObjectKey, mappedCode) { true }
    }

    private fun markFailedAndDeleteStaging(
        uploadId: UUID,
        stagingKey: String,
        errorCode: String,
        lockAttempt: () -> Boolean
    ) {
        val failed = transactions.execute {
            if (!lockAttempt()) return@execute false
            val current = sessions.findById(uploadId).orElse(null) ?: return@execute false
            if (current.status != PhotoUploadSessionStatus.PROCESSING) return@execute false
            current.markFailed(errorCode, clock.instant())
            true
        }
        if (failed == true) deleteStaging(stagingKey)
    }

    private fun deleteStaging(stagingKey: String) {
        metrics.cleanup { storage.deleteStaging(stagingKey) }
    }

    private fun toCommand(session: PhotoUploadSession) = PhotoUploadCommand(
        bunchId = session.bunchId,
        memberId = session.memberId,
        uploadBatchId = session.uploadBatchId,
        capturedDate = session.capturedDate,
        capturedTime = session.capturedTime,
        originalFileHash = session.originalFileHash,
        capturedUtcOffset = session.capturedUtcOffset,
        sourceType = session.sourceType,
        capturedMillis = session.capturedMillis,
        deviceModel = session.deviceModel
    )

    private fun parseUploadId(targetKey: String): UUID? = try {
        UUID.fromString(targetKey)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        const val JOB_TYPE = "PHOTO_UPLOAD_PROCESS"
    }
}
