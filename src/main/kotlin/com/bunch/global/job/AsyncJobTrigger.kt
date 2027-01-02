package com.bunch.global.job

import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Component
@ConditionalOnProperty(prefix = "async-job.worker", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class AsyncJobTrigger(
    private val worker: AsyncJobWorker,
    @Value("\${async-job.worker.parallelism:7}")
    configuredParallelism: Int = 7
) {
    private val parallelism = workerSlots(configuredParallelism, Runtime.getRuntime().maxMemory())
    private val logger = LoggerFactory.getLogger(javaClass)

    // Only wakeups are coalesced. Jobs stay in PostgreSQL until a thread is free to run one.
    private val executor = ThreadPoolExecutor(
        parallelism, parallelism, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(parallelism),
        { task -> Thread(task, "async-job-worker").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy()
    )

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onEnqueued(@Suppress("UNUSED_PARAMETER") event: AsyncJobEnqueuedEvent) = poll()

    @Scheduled(fixedDelayString = "\${async-job.worker.poll-interval-ms:2000}")
    fun poll() {
        executor.execute(::drain)
    }

    private fun drain() {
        if (executor.isShutdown) return
        try {
            // A quiet poll costs one query. Each busy slot wakes another after its first claim.
            val full = worker.runBatch(stopping = { executor.isShutdown }, onFirstClaim = ::poll)
            if (full) poll()
        } catch (ex: Exception) {
            logger.warn("Async job polling failed: {}", ex.javaClass.simpleName)
        }
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdown()
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) executor.shutdownNow()
        } catch (_: InterruptedException) {
            executor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }
}

// Keep database work and native image encoders from competing for the entire application heap.
internal fun workerSlots(configured: Int, heapBytes: Long): Int {
    require(configured > 0)
    val cap = when {
        heapBytes < 768L * 1024 * 1024 -> 2
        heapBytes < 1536L * 1024 * 1024 -> 6
        else -> 8
    }
    return minOf(configured, cap)
}
