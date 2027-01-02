package com.bunch.global.job

import com.bunch.global.exception.BusinessException
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

@Component
class AsyncJobWorker(
    private val jobs: AsyncJobRepository,
    handlers: List<AsyncJobHandler>,
    transactionManager: PlatformTransactionManager,
    @Value("\${async-job.worker.batch-size:10}")
    private val batchSize: Int,
    @Value("\${async-job.worker.lease-seconds:300}")
    private val leaseSeconds: Long,
    @Value("\${async-job.retry.max-attempts:5}")
    private val maxAttempts: Int,
    @Value("\${async-job.retry.base-seconds:10}")
    private val retryBaseSeconds: Long,
    registry: MeterRegistry? = null
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)
    private val handlersByType: Map<String, AsyncJobHandler> = handlers
        .groupBy { it.jobType }
        .mapValues { (type, sameType) ->
            check(sameType.size == 1) { "Duplicate async job handler: $type" }
            sameType.single()
        }

    private val active = AtomicInteger()
    private val waitTime = registry?.let {
        it.gauge("async.job.active", active)
        Timer.builder("async.job.queue.wait").publishPercentileHistogram().register(it)
    }

    init {
        require(batchSize > 0)
    }

    /** A fixed time keeps retry and lease tests deterministic. Live drains refresh time for each job. */
    fun runOnce(now: Instant = Instant.now()): Int =
        processBatch(now, stopping = { false }, onFirstClaim = {}).executed

    internal fun runBatch(stopping: () -> Boolean, onFirstClaim: () -> Unit): Boolean =
        processBatch(null, stopping, onFirstClaim).full

    private fun processBatch(
        fixedTime: Instant?,
        stopping: () -> Boolean,
        onFirstClaim: () -> Unit
    ): BatchResult {
        var executed = 0
        repeat(batchSize) { index ->
            if (stopping()) return BatchResult(executed, false)
            val job = claim(fixedTime ?: Instant.now()) ?: return BatchResult(executed, false)
            if (index == 0) onFirstClaim()
            if (job.status == AsyncJobStatus.FAILED) {
                notifyFinalFailure(job.jobType, job.targetKey, LEASE_EXPIRED)
                return@repeat
            }

            executed++
            waitTime?.record(Duration.between(job.nextAttemptAt, fixedTime ?: Instant.now()))
            active.incrementAndGet()
            try {
                execute(job, fixedTime)
            } catch (ex: Exception) {
                // The job stays RUNNING and is claimed again after its lease expires.
                logger.warn(
                    "Async job bookkeeping failed: id={}, type={}, error={}",
                    job.id, job.jobType, ex.javaClass.simpleName
                )
            } finally {
                active.decrementAndGet()
            }
        }
        return BatchResult(executed, true)
    }

    private fun claim(now: Instant): AsyncJob? = transactions.execute {
        val job = jobs.findDueForClaim(now, 1).firstOrNull() ?: return@execute null
        job.updatedAt = now
        if (job.attempts >= maxAttempts) {
            job.status = AsyncJobStatus.FAILED
            job.leaseUntil = null
            job.lastErrorCode = LEASE_EXPIRED
        } else {
            job.attempts += 1
            job.status = AsyncJobStatus.RUNNING
            job.leaseUntil = now.plusSeconds(leaseSeconds)
        }
        job
    }

    private fun execute(job: AsyncJob, fixedTime: Instant?) {
        val handler = handlersByType[job.jobType]
        if (handler == null) {
            // A missing handler will not appear by retrying.
            recordFailure(job, UNKNOWN_JOB_TYPE, fixedTime ?: Instant.now(), retryable = false)
            return
        }

        try {
            handler.handle(job.targetKey) { jobs.lockAttempt(job.id, job.attempts) != null }
        } catch (ex: Exception) {
            recordFailure(job, errorCode(ex), fixedTime ?: Instant.now(), retryable = true)
            return
        }

        val updated = transactions.execute { jobs.markSucceeded(job.id, job.attempts, fixedTime ?: Instant.now()) }
        if (updated != 1) warnStale(job)
    }

    private fun recordFailure(
        job: AsyncJob,
        errorCode: String,
        now: Instant,
        retryable: Boolean
    ) {
        val finalAttempt = !retryable || job.attempts >= maxAttempts
        val updated = transactions.execute {
            if (finalAttempt) {
                jobs.markFailed(job.id, job.attempts, errorCode, now)
            } else {
                jobs.markRetry(job.id, job.attempts, now.plus(backoff(job.attempts)), errorCode, now)
            }
        }
        logger.warn(
            "Async job failed: id={}, type={}, attempt={}, error={}, retry={}",
            job.id,
            job.jobType,
            job.attempts,
            errorCode,
            !finalAttempt
        )
        if (updated != 1) {
            warnStale(job)
            return
        }
        if (finalAttempt) {
            notifyFinalFailure(job.jobType, job.targetKey, errorCode)
        }
    }

    private fun notifyFinalFailure(jobType: String, targetKey: String, errorCode: String) {
        val handler = handlersByType[jobType] ?: return
        try {
            handler.onFinalFailure(targetKey, errorCode)
        } catch (ex: Exception) {
            logger.warn(
                "Async job final failure hook failed: type={}, error={}",
                jobType,
                ex.javaClass.simpleName
            )
        }
    }

    private fun warnStale(job: AsyncJob) {
        logger.warn("Async job result ignored, attempt is no longer current: id={}, type={}", job.id, job.jobType)
    }

    // base * 2^(attempt - 1), capped so a long outage does not push retries out of reach.
    private fun backoff(attempts: Int): Duration {
        val exponent = (attempts - 1).coerceIn(0, MAX_EXPONENT)
        val seconds = (retryBaseSeconds shl exponent).coerceAtMost(MAX_BACKOFF_SECONDS)
        return Duration.ofSeconds(seconds)
    }

    // Only the code or the class name is stored; messages can contain secrets.
    private fun errorCode(ex: Exception): String =
        ((ex as? BusinessException)?.errorCode?.code ?: ex.javaClass.simpleName).take(MAX_ERROR_CODE_LENGTH)

    private data class BatchResult(val executed: Int, val full: Boolean)

    companion object {
        const val UNKNOWN_JOB_TYPE = "UNKNOWN_JOB_TYPE"
        const val LEASE_EXPIRED = "LEASE_EXPIRED"
        private const val MAX_EXPONENT = 20
        private const val MAX_BACKOFF_SECONDS = 3600L
        private const val MAX_ERROR_CODE_LENGTH = 64
    }
}
