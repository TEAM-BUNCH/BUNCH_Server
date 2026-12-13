package com.bunch.global.job

import jakarta.annotation.PreDestroy
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wakes [AsyncJobWorker] immediately after commit so interactive uploads do not wait for the polling interval.
 */
@Component
@ConditionalOnProperty(
    prefix = "async-job.worker",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true
)
class AsyncJobTrigger(
    private val worker: AsyncJobWorker
) {
    private val scheduled = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "async-job-trigger").apply { isDaemon = true }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onEnqueued(@Suppress("UNUSED_PARAMETER") event: AsyncJobEnqueuedEvent) {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            executor.execute {
                scheduled.set(false)
                worker.poll()
            }
        } catch (_: RejectedExecutionException) {
            scheduled.set(false)
        }
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdown()
    }
}
