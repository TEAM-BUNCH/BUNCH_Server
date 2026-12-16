package com.bunch.photo.infra

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.PhotoImageStorage
import com.bunch.global.job.AsyncJobService
import com.bunch.photo.application.PhotoUploadAsyncJobHandler
import com.bunch.photo.domain.PhotoUploadSessionRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Periodically inspects aged PRESIGNED upload sessions against R2 staging so background direct PUTs
 * that complete without an explicit complete call are still promoted to PROCESSING, and abandoned
 * expired sessions past the grace window are retired as FAILED.
 */
@Component
class PhotoUploadSessionSweeper(
    private val sessions: PhotoUploadSessionRepository,
    private val storage: PhotoImageStorage,
    private val asyncJobs: AsyncJobService,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock = Clock.systemUTC()
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    // Scheduling is switched on by SchedulingConfig; without it this method is never called.
    @Scheduled(fixedDelayString = "\${photo.upload-sweep.interval-ms:30000}")
    fun poll() {
        try {
            sweep()
        } catch (ex: Exception) {
            // Never log exception messages: they may carry URLs or credentials.
            logger.warn("Sweeping presigned photo upload sessions failed: {}", ex.javaClass.simpleName)
        }
    }

    /** Scans aged PRESIGNED sessions and promotes valid staged objects to PROCESSING. */
    fun sweep(now: Instant = clock.instant()): Int {
        val createdBefore = now.minus(MIN_AGE)
        var afterExpiresAt: Instant? = null
        var afterId: UUID? = null
        var scanned = 0
        var promoted = 0
        var expired = 0
        val pageSize = PageRequest.of(0, BATCH_SIZE)

        while (scanned < MAX_SCANNED_PER_SWEEP) {
            val batch = if (afterExpiresAt == null || afterId == null) {
                sessions.findPresignedForSweep(createdBefore, pageSize)
            } else {
                sessions.findPresignedForSweepAfter(createdBefore, afterExpiresAt, afterId, pageSize)
            }
            if (batch.isEmpty()) break

            val last = batch.last()
            afterExpiresAt = last.expiresAt
            afterId = last.id
            scanned += batch.size

            for (session in batch) {
                val head = try {
                    storage.headStaging(session.stagingObjectKey)
                } catch (_: BusinessException) {
                    continue
                }
                val valid = head != null &&
                    head.contentLength == session.contentLength &&
                    (head.contentType == null || head.contentType.equals(session.contentType, ignoreCase = true))

                if (valid) {
                    val transitioned = transactions.execute {
                        val updated = sessions.transitionToProcessing(session.id, now)
                        if (updated == 1) {
                            asyncJobs.enqueue(PhotoUploadAsyncJobHandler.JOB_TYPE, session.id.toString())
                        }
                        updated
                    } ?: 0
                    if (transitioned == 1) promoted += 1
                } else if (now.isAfter(session.expiresAt.plus(EXPIRY_GRACE))) {
                    val failed = transactions.execute {
                        sessions.transitionPresignedToFailed(session.id, ErrorCode.INVALID_INPUT.code, now)
                    } ?: 0
                    if (failed == 1) {
                        expired += 1
                        if (head != null) {
                            storage.deleteStaging(session.stagingObjectKey)
                        }
                    }
                }
            }

            if (batch.size < BATCH_SIZE) break
        }

        if (promoted > 0 || expired > 0) {
            logger.info("Presigned photo upload sweep finished: promoted={}, expired={}", promoted, expired)
        }
        return promoted
    }

    companion object {
        val MIN_AGE: Duration = Duration.ofSeconds(30)
        val EXPIRY_GRACE: Duration = Duration.ofMinutes(10)
        const val BATCH_SIZE = 50
        const val MAX_SCANNED_PER_SWEEP = 500
    }
}
