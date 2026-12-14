package com.bunch.report.infra

import com.bunch.report.domain.ModerationRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * Closes the reports of targets that were deleted before they were handled (admin specification 9.3.3). A target goes
 * away in several ways (its writer, a withdrawal, a deleted bundle or bunch), so what is gone is looked for here
 * instead of each of them telling. It also closes those of targets deleted before this was made.
 */
@Component
class RemovedTargetReportSweeper(
    private val moderation: ModerationRepository,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    // Scheduling is switched on by SchedulingConfig; without it this method is never called.
    @Scheduled(fixedDelayString = "\${admin.report-sweep.interval-ms:60000}")
    fun poll() {
        try {
            sweep()
        } catch (ex: Exception) {
            // Never include the exception message: it may carry URLs or credentials.
            logger.warn("Closing the reports of removed targets failed: {}", ex.javaClass.simpleName)
        }
    }

    /** Closes them now. The reports and their history change together. */
    fun sweep() {
        val targets = transactions.execute {
            val now = clock.instant()
            moderation.closeReportsOfRemovedContent(now) + moderation.closeReportsOfRemovedBunches(now)
        } ?: 0
        if (targets > 0) logger.info("Reports of removed targets closed: targets={}", targets)
    }
}
