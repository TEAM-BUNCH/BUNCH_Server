package com.bunch.report.infra

import com.bunch.report.domain.ReportRetentionRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.ZoneOffset

/**
 * Destroys report records a year (`report.retention.years`) after they were handled: the reports, what was stored of
 * their targets and the history of what was done, and the suspensions of bunches and members. A report that is not
 * handled yet, and a suspension that has not ended, are kept however old they are. The reports of a hidden bundle or
 * comment are counted from the day it was shown again or removed.
 */
@Component
class ReportRetentionPurger(
    private val retention: ReportRetentionRepository,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    @Value("\${report.retention.years:1}")
    private val retentionYears: Long
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    init {
        // A period of zero or less would remove what has to be kept.
        require(retentionYears >= 1) { "report.retention.years must be at least 1." }
    }

    // Scheduling is switched on by SchedulingConfig; without it this method is never called.
    @Scheduled(
        fixedDelayString = "\${report.retention.interval-ms:86400000}",
        initialDelayString = "\${report.retention.initial-delay-ms:600000}"
    )
    fun poll() {
        try {
            purge()
        } catch (ex: Exception) {
            // Never include the exception message: it may carry what was reported.
            logger.warn("Removing old report records failed: {}", ex.javaClass.simpleName)
        }
    }

    /** Removes what is past its retention now. */
    fun purge() {
        val cutoff = clock.instant().atZone(ZoneOffset.UTC).minusYears(retentionYears).toInstant()
        transactions.executeWithoutResult {
            // Before anything is removed, so a target that went away while hidden is counted from now, not from when
            // its report was handled.
            retention.markRemovedTargets(clock.instant())
            val reports = retention.deleteContentReportsHandledBefore(cutoff) +
                retention.deleteProfileReportsHandledBefore(cutoff)
            // After the reports, so the history of a target that has just lost its last one goes too.
            val actions = retention.deleteActionsWithoutReportsBefore(cutoff)
            // A withdrawal is noted when it happens; this only finds the ones that were made before that was done.
            retention.markWithdrawnMembers(clock.instant())
            val suspensions = retention.deleteBunchSuspensionsEndedBefore(cutoff) +
                retention.deleteMemberSuspensionsEndedBefore(cutoff)
            if (reports > 0 || actions > 0 || suspensions > 0) {
                logger.info(
                    "Old report records removed: reports={}, actions={}, suspensions={}",
                    reports,
                    actions,
                    suspensions
                )
            }
        }
    }
}
