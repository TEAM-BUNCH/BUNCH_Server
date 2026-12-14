package com.bunch.report.infra

import com.bunch.report.application.SuspensionPushWriter
import com.bunch.bunch.domain.BunchRepository
import com.bunch.report.domain.BunchSuspensionRepository
import com.bunch.report.domain.MemberSuspensionRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.temporal.ChronoUnit

/**
 * Periodically checks for timed suspensions that have expired and enqueues their release push notifications once
 * without blocking time-based access checks.
 */
@Component
class SuspensionExpiryPushSweeper(
    private val bunchSuspensions: BunchSuspensionRepository,
    private val memberSuspensions: MemberSuspensionRepository,
    private val bunches: BunchRepository,
    private val suspensionPushes: SuspensionPushWriter,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    // Scheduling is switched on by SchedulingConfig; without it this method is never called.
    @Scheduled(fixedDelayString = "\${admin.suspension-expiry-push.interval-ms:60000}")
    fun poll() {
        try {
            sweep()
        } catch (ex: Exception) {
            logger.warn("Enqueuing expired suspension release pushes failed: {}", ex.javaClass.simpleName)
        }
    }

    /** Claims expired suspensions and enqueues release pushes in batches. Returns total claimed records. */
    fun sweep(): Int {
        var totalClaimed = 0
        while (true) {
            val batchClaimed = transactions.execute {
                val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
                val expiredBunches = bunchSuspensions.claimExpiredForReleasePush(now, BATCH_SIZE)
                expiredBunches.forEach { expired ->
                    val bunch = bunches.findById(expired.bunchId).orElse(null)
                    if (bunch != null) {
                        suspensionPushes.enqueueBunchReleased(expired.id, bunch.id, bunch.name, now)
                    }
                }
                val expiredMembers = memberSuspensions.claimExpiredForReleasePush(now, BATCH_SIZE)
                expiredMembers.forEach { expired ->
                    suspensionPushes.enqueueMemberReleased(expired.id, expired.memberId, now)
                }
                expiredBunches.size + expiredMembers.size
            } ?: 0
            totalClaimed += batchClaimed
            if (batchClaimed < BATCH_SIZE) break
        }
        if (totalClaimed > 0) {
            logger.info("Expired suspension release pushes claimed: count={}", totalClaimed)
        }
        return totalClaimed
    }

    private companion object {
        const val BATCH_SIZE = 50
    }
}
