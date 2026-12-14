package com.bunch.admin.application

import com.bunch.bunch.domain.BunchRepository
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.report.domain.BunchSuspensionRepository
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.ModerationRepository
import com.bunch.report.application.SuspensionPushWriter
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.temporal.ChronoUnit

/** Releases a suspension of a bunch before its end (admin specification 9.2.10). */
@Service
class AdminBunchSuspensionService(
    private val suspensions: BunchSuspensionRepository,
    private val moderation: ModerationRepository,
    private val bunches: BunchRepository,
    private val suspensionPushes: SuspensionPushWriter,
    private val clock: Clock
) {
    /**
     * Releases the suspension the bunch is under. The bunch is locked the way a report of it is, so a release and a
     * new suspension at the same time follow one another.
     */
    @Transactional
    fun release(
        adminId: Long,
        bunchId: Long
    ) {
        val bunch = bunches.findLocked(bunchId) ?: throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)

        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val suspensionId = suspensions.release(bunchId, now, adminId)
            ?: throw BusinessException(ErrorCode.REPORT_STATE_CONFLICT)
        moderation.record(
            ModerationActionType.SUSPEND_RELEASE,
            "BUNCH",
            bunchId,
            targetMemberId = null,
            reason = null,
            memo = null,
            adminId = adminId,
            createdAt = now
        )
        suspensionPushes.enqueueBunchReleased(suspensionId, bunch.id, bunch.name, now)
    }
}
