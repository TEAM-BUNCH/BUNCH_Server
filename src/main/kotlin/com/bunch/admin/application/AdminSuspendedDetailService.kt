package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminAccountState
import com.bunch.admin.api.dto.AdminBunchDetailResponse
import com.bunch.admin.api.dto.AdminLastBunchSuspension
import com.bunch.admin.api.dto.AdminLastSuspension
import com.bunch.admin.api.dto.AdminMemberBunch
import com.bunch.admin.api.dto.AdminMemberDetailResponse
import com.bunch.admin.api.dto.AdminReceivedCounts
import com.bunch.admin.api.dto.AdminSuspensionEvent
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.ImageUrls
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.ReceivedReportRepository
import com.bunch.report.domain.ReleaseType
import com.bunch.report.domain.ReportOwner
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.SuspensionRecordRepository
import com.bunch.report.domain.StoredSuspension
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The detail of a member or a bunch that is or was suspended (admin specification 9.2.4, 9.2.8, 9.2.11). */
@Service
class AdminSuspendedDetailService(
    private val records: SuspensionRecordRepository,
    private val reports: ReceivedReportRepository,
    private val received: AdminReceivedReportService,
    private val imageUrls: ImageUrls,
    private val clock: Clock
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun member(memberId: Long): AdminMemberDetailResponse {
        val suspensions = records.findOfMember(memberId)
        val latest = suspensions.firstOrNull() ?: throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
        val profile = records.findMember(memberId) ?: throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
        val now = clock.instant()
        val active = latest.activeAt(now)

        return AdminMemberDetailResponse(
            memberId = memberId,
            nickname = profile.nickname,
            profileImageUrl = imageUrls.profile(profile.imageKey),
            provider = profile.provider,
            accountStatus = when {
                profile.withdrawn -> AdminAccountState.WITHDRAWN
                active -> AdminAccountState.SUSPENDED
                else -> AdminAccountState.NORMAL
            },
            lastSuspension = AdminLastSuspension(
                startedAt = latest.startedAt,
                endsAt = latest.endsAt,
                period = latest.period,
                reason = latest.reason,
                releasedAt = latest.endedAt(now),
                releaseType = latest.releaseType(now)
            ),
            suspensionCount = suspensions.size,
            reportCounts = counts(ReportOwner.MEMBER, memberId, suspensions, now),
            bunches = records.findBunchesOfMember(memberId).map { AdminMemberBunch(it.bunchId, it.name, it.role) },
            latestReport = received.latest(ReportOwner.MEMBER, memberId),
            history = history(suspensions, now)
        )
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun bunch(bunchId: Long): AdminBunchDetailResponse {
        val suspensions = records.findOfBunch(bunchId)
        val latest = suspensions.firstOrNull() ?: throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
        val profile = records.findBunch(bunchId)
        val now = clock.instant()

        return AdminBunchDetailResponse(
            bunchId = bunchId,
            name = profile.name,
            imageUrl = imageUrls.profile(profile.imageKey),
            createdAt = profile.createdAt,
            status = if (latest.activeAt(now)) AdminAccountState.SUSPENDED else AdminAccountState.NORMAL,
            deleted = profile.deleted,
            adminNickname = profile.adminNickname,
            memberCount = profile.memberCount,
            lastSuspension = AdminLastBunchSuspension(
                startedAt = latest.startedAt,
                endsAt = latest.endsAt,
                period = latest.period,
                reason = latest.reason,
                cumulativeCount = latest.countedBundles,
                releasedAt = latest.endedAt(now),
                releaseType = latest.releaseType(now)
            ),
            suspensionCount = suspensions.size,
            reportCounts = counts(ReportOwner.BUNCH, bunchId, suspensions, now),
            latestReport = received.latest(ReportOwner.BUNCH, bunchId),
            history = history(suspensions, now)
        )
    }

    private fun counts(
        owner: ReportOwner,
        ownerId: Long,
        suspensions: List<StoredSuspension>,
        now: Instant
    ): AdminReceivedCounts {
        val counts = reports.count(owner, ownerId)
        // What the writer deleted is counted over the range of the cumulative count (9.3.14 logic 6). While a
        // suspension lasts nothing is counted, so the range is the one up to its start.
        val latest = suspensions.first()
        val until = if (latest.activeAt(now)) latest.startedAt else now
        val before = if (latest.activeAt(now)) suspensions.drop(1) else suspensions
        val lastEnd = before.mapNotNull { it.endedAt(now) }.maxOrNull()
        val window = until.minus(Duration.ofDays(WINDOW_DAYS))
        val since = if (lastEnd != null && lastEnd.isAfter(window)) lastEnd else window

        return AdminReceivedCounts(
            total = counts.total,
            actioned = counts.byStatus[ReportStatus.ACTIONED] ?: 0L,
            dismissed = counts.byStatus[ReportStatus.DISMISSED] ?: 0L,
            duplicate = counts.duplicate,
            selfDeleted = reports.countSelfDeleted(owner, ownerId, since, until)
        )
    }

    // Every suspension, and its end once it is over, the latest first (9.2.11).
    private fun history(
        suspensions: List<StoredSuspension>,
        now: Instant
    ): List<AdminSuspensionEvent> = suspensions.flatMap { found ->
        val made = AdminSuspensionEvent(
            found.startedAt,
            ModerationActionType.SUSPEND,
            found.period,
            found.reason,
            releaseType = null
        )
        val ended = found.endedAt(now)?.let {
            AdminSuspensionEvent(it, ModerationActionType.SUSPEND_RELEASE, null, null, found.releaseType(now))
        }
        listOfNotNull(ended, made)
    }.sortedByDescending { it.processedAt }

    private fun StoredSuspension.activeAt(now: Instant): Boolean =
        releasedAt == null && (endsAt == null || endsAt.isAfter(now))

    // When it was over: its release, or its end when that came first.
    private fun StoredSuspension.endedAt(now: Instant): Instant? =
        if (activeAt(now)) null else listOfNotNull(releasedAt, endsAt).minOrNull()

    private fun StoredSuspension.releaseType(now: Instant): ReleaseType? = when {
        activeAt(now) -> null
        releasedAt != null && (endsAt == null || releasedAt.isBefore(endsAt)) -> ReleaseType.ADMIN
        else -> ReleaseType.EXPIRED
    }

    private companion object {
        const val WINDOW_DAYS = 90L
    }
}
