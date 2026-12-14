package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminAccountState
import com.bunch.admin.api.dto.AdminReceivedBunch
import com.bunch.admin.api.dto.AdminReceivedReport
import com.bunch.admin.api.dto.AdminReceivedReportListResponse
import com.bunch.admin.api.dto.AdminReceivedResult
import com.bunch.social.domain.BunchReportReason
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.report.domain.BunchSuspensionRepository
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.ReceivedReportRepository
import com.bunch.report.domain.ReportOwner
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.ReportTargetType
import com.bunch.report.domain.SuspensionRecordRepository
import com.bunch.report.domain.ReceivedReportRow
import com.bunch.report.domain.StoredSuspension
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64

/**
 * The reports a member that was suspended received (admin specification 9.2.5), and those of a bunch (9.2.9), which
 * the count of a bundle report leads to also when the bunch was never suspended (9.3.15).
 */
@Service
class AdminReceivedReportService(
    private val reports: ReceivedReportRepository,
    private val records: SuspensionRecordRepository,
    private val bunchSuspensions: BunchSuspensionRepository,
    private val clock: Clock
) {
    /** A page of them, the latest first, after the one the cursor names. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        owner: ReportOwner,
        ownerId: Long,
        status: ReportStatus?,
        reason: BunchReportReason?,
        cursor: String?,
        size: Int
    ): AdminReceivedReportListResponse {
        if (size !in 1..MAX_SIZE) throw BusinessException(ErrorCode.INVALID_INPUT)
        val after = cursor?.let(::decode)
        val suspensions = if (owner == ReportOwner.MEMBER) {
            records.findOfMember(ownerId)
        } else {
            records.findOfBunch(ownerId)
        }
        // Of members, only those that were ever suspended are managed here (9.2.1).
        if (owner == ReportOwner.MEMBER && suspensions.isEmpty()) notFound()

        val counts = reports.count(owner, ownerId)
        val bunch = if (owner == ReportOwner.BUNCH) bunch(ownerId, suspensions, counts.total) else null
        val rows = reports.find(owner, ownerId, status, reason, after?.first, after?.second, size + 1)
        val items = rows.take(size).map { view(owner, it) }

        return AdminReceivedReportListResponse(
            items = items,
            totalCount = counts.total,
            statusCounts = ReportStatus.entries.associateWith { counts.byStatus[it] ?: 0L },
            nextCursor = if (rows.size > size) items.last().let { encode(it.reportedAt, it.reportNo) } else null,
            bunch = bunch
        )
    }

    /** The latest one, for the detail (9.2.4), or null when none is left. */
    fun latest(
        owner: ReportOwner,
        ownerId: Long
    ): AdminReceivedReport? =
        reports.find(owner, ownerId, null, null, null, null, 1).firstOrNull()?.let { view(owner, it) }

    // A bunch that is gone is still read while something is left of it; one nothing is known of is not found.
    private fun bunch(
        bunchId: Long,
        suspensions: List<StoredSuspension>,
        reportCount: Long
    ): AdminReceivedBunch {
        val profile = records.findBunch(bunchId)
        if (profile.deleted && suspensions.isEmpty() && reportCount == 0L) notFound()
        val suspended = bunchSuspensions.findActive(bunchId, clock.instant()) != null

        return AdminReceivedBunch(
            bunchId = bunchId,
            name = profile.name,
            status = if (suspended) AdminAccountState.SUSPENDED else AdminAccountState.NORMAL,
            deleted = profile.deleted,
            adminNickname = profile.adminNickname,
            memberCount = profile.memberCount
        )
    }

    private fun notFound(): Nothing = throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)

    private fun view(
        owner: ReportOwner,
        row: ReceivedReportRow
    ) = AdminReceivedReport(
        reportNo = row.reportNo,
        type = when {
            owner == ReportOwner.BUNCH -> ReportTargetType.BUNDLE
            row.reply -> ReportTargetType.REPLY
            else -> ReportTargetType.COMMENT
        },
        status = row.status,
        content = row.content,
        reason = row.reason,
        reporterBunchName = row.reporterBunchName,
        reporterNickname = row.reporterNickname,
        reporterWithdrawn = row.reporterWithdrawn,
        reportedAt = row.reportedAt,
        processedAt = row.processedAt,
        result = row.action?.let(::result),
        period = row.period
    )

    private fun result(action: ModerationActionType): AdminReceivedResult? = when (action) {
        ModerationActionType.HIDE -> AdminReceivedResult.HIDDEN
        ModerationActionType.DELETE -> AdminReceivedResult.DELETED
        ModerationActionType.SUSPEND -> AdminReceivedResult.SUSPENDED
        ModerationActionType.SUSPEND_BULK -> AdminReceivedResult.SUSPENDED_BULK
        ModerationActionType.DISMISS -> AdminReceivedResult.DISMISSED
        ModerationActionType.AUTHOR_DELETED -> AdminReceivedResult.AUTHOR_DELETED
        ModerationActionType.AUTHOR_WITHDRAWN -> AdminReceivedResult.AUTHOR_WITHDRAWN
        ModerationActionType.UNHIDE, ModerationActionType.SUSPEND_RELEASE -> null
    }

    private fun encode(
        reportedAt: Instant,
        reportNo: Long
    ): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$reportedAt,$reportNo".toByteArray())

    private fun decode(cursor: String): Pair<Instant, Long> = try {
        val parts = String(Base64.getUrlDecoder().decode(cursor)).split(",")
        require(parts.size == 2)
        Instant.parse(parts[0]) to parts[1].toLong()
    } catch (e: IllegalArgumentException) {
        throw BusinessException(ErrorCode.INVALID_INPUT)
    } catch (e: DateTimeParseException) {
        throw BusinessException(ErrorCode.INVALID_INPUT)
    }

    private companion object {
        const val MAX_SIZE = 50
    }
}
