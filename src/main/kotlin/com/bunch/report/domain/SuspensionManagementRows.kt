package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.MembershipRole
import java.time.Instant

/** One suspension as it is stored. */
data class StoredSuspension(
    val period: SuspensionPeriod,
    val startedAt: Instant,
    val endsAt: Instant?,
    val reason: BunchReportReason?,
    val releasedAt: Instant?,
    // Of a bunch only, and null for one made before it was stored.
    val countedBundles: Int?
)

/** A member in the list, with their latest suspension. [releasedAt] is set when it is over. */
data class SuspendedMemberRow(
    val memberId: Long,
    val nickname: String?,
    val withdrawn: Boolean,
    val bunchName: String?,
    val bunchCount: Int,
    val startedAt: Instant,
    val reason: BunchReportReason?,
    val period: SuspensionPeriod,
    val endsAt: Instant?,
    val releasedAt: Instant?
)

/** A bunch in the list, with its latest suspension. The name of a deleted one is that of its latest report. */
data class SuspendedBunchRow(
    val bunchId: Long,
    val name: String?,
    val adminNickname: String?,
    val deleted: Boolean,
    val startedAt: Instant,
    val reason: BunchReportReason?,
    val period: SuspensionPeriod,
    val endsAt: Instant?,
    val releasedAt: Instant?
)

data class MemberProfileRow(
    val nickname: String?,
    val withdrawn: Boolean,
    val imageKey: String?,
    val provider: String?
)

data class MemberBunchRow(
    val bunchId: Long,
    val name: String,
    val role: MembershipRole
)

data class BunchProfileRow(
    val name: String?,
    val imageKey: String?,
    val createdAt: Instant?,
    val deleted: Boolean,
    val adminNickname: String?,
    val memberCount: Int
)

data class ReceivedReportCounts(
    val total: Long,
    val byStatus: Map<ReportStatus, Long>,
    // Reports of a target by a bunch that reported it before (9.3.3 logic 6).
    val duplicate: Long
)

/** One received report, with what was done when it was handled. */
data class ReceivedReportRow(
    val reportNo: Long,
    val reply: Boolean,
    val status: ReportStatus,
    val content: String?,
    val reason: BunchReportReason,
    val reporterBunchName: String?,
    val reporterNickname: String?,
    val reporterWithdrawn: Boolean,
    val reportedAt: Instant,
    val processedAt: Instant?,
    val action: ModerationActionType?,
    val period: SuspensionPeriod?
)
