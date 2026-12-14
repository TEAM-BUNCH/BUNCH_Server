package com.bunch.admin.api.dto

import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.MembershipRole
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.ReleaseType
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.ReportTargetType
import com.bunch.report.domain.SuspensionPeriod
import java.time.Instant

/** Whether someone who was suspended is suspended now. A member who withdrew is told of as that (9.2.3). */
enum class AdminAccountState {
    SUSPENDED,
    NORMAL,
    WITHDRAWN
}

/** How a received report was handled (9.2.5, 9.2.9). */
enum class AdminReceivedResult {
    HIDDEN,
    DELETED,
    SUSPENDED,
    SUSPENDED_BULK,
    DISMISSED,
    AUTHOR_DELETED,
    AUTHOR_WITHDRAWN
}

/** The numbers beside the two tabs, by the chosen state (9.2.1 logic 2). */
data class AdminSuspensionTabCounts(
    val members: Long,
    val bunches: Long
)

data class AdminSuspendedMemberListResponse(
    val items: List<AdminSuspendedMember>,
    val totalCount: Long,
    val tabCounts: AdminSuspensionTabCounts,
    val page: Int,
    val size: Int
)

/** A member in the list, by their latest suspension (9.2.3). [releasedAt] is set when it is over. */
data class AdminSuspendedMember(
    val memberId: Long,
    val nickname: String?,
    val bunchName: String?,
    val otherBunchCount: Int,
    val accountStatus: AdminAccountState,
    val startedAt: Instant,
    val reason: BunchReportReason?,
    val period: SuspensionPeriod,
    val endsAt: Instant?,
    val releasedAt: Instant?
)

data class AdminSuspendedBunchListResponse(
    val items: List<AdminSuspendedBunch>,
    val totalCount: Long,
    val tabCounts: AdminSuspensionTabCounts,
    val page: Int,
    val size: Int
)

data class AdminSuspendedBunch(
    val bunchId: Long,
    val name: String?,
    val adminNickname: String?,
    val status: AdminAccountState,
    val deleted: Boolean,
    val startedAt: Instant,
    val reason: BunchReportReason?,
    val period: SuspensionPeriod,
    val endsAt: Instant?,
    val releasedAt: Instant?
)

data class AdminMemberDetailResponse(
    val memberId: Long,
    val nickname: String?,
    val profileImageUrl: String?,
    val provider: String?,
    val accountStatus: AdminAccountState,
    val lastSuspension: AdminLastSuspension,
    val suspensionCount: Int,
    val reportCounts: AdminReceivedCounts,
    val bunches: List<AdminMemberBunch>,
    val latestReport: AdminReceivedReport?,
    val history: List<AdminSuspensionEvent>
)

data class AdminBunchDetailResponse(
    val bunchId: Long,
    val name: String?,
    val imageUrl: String?,
    val createdAt: Instant?,
    val status: AdminAccountState,
    val deleted: Boolean,
    val adminNickname: String?,
    val memberCount: Int,
    val lastSuspension: AdminLastBunchSuspension,
    val suspensionCount: Int,
    val reportCounts: AdminReceivedCounts,
    val latestReport: AdminReceivedReport?,
    val history: List<AdminSuspensionEvent>
)

data class AdminLastSuspension(
    val startedAt: Instant,
    val endsAt: Instant?,
    val period: SuspensionPeriod,
    val reason: BunchReportReason?,
    val releasedAt: Instant?,
    val releaseType: ReleaseType?
)

data class AdminLastBunchSuspension(
    val startedAt: Instant,
    val endsAt: Instant?,
    val period: SuspensionPeriod,
    val reason: BunchReportReason?,
    // The bundles counted when it was made (9.2.8 logic 2); null for one made before this was stored.
    val cumulativeCount: Int?,
    val releasedAt: Instant?,
    val releaseType: ReleaseType?
)

/** The reports received, and the reported contents their writer deleted (9.2.4, 9.3.14 logic 6). */
data class AdminReceivedCounts(
    val total: Long,
    val actioned: Long,
    val dismissed: Long,
    val duplicate: Long,
    val selfDeleted: Long
)

data class AdminMemberBunch(
    val bunchId: Long,
    val name: String,
    val role: MembershipRole
)

/** A suspension or its end in the history (9.2.4, 9.2.11). */
data class AdminSuspensionEvent(
    val processedAt: Instant,
    val type: ModerationActionType,
    val period: SuspensionPeriod?,
    val reason: BunchReportReason?,
    val releaseType: ReleaseType?
)

data class AdminReceivedReportListResponse(
    val items: List<AdminReceivedReport>,
    // All the received reports, whatever the filters are.
    val totalCount: Long,
    val statusCounts: Map<ReportStatus, Long>,
    val nextCursor: String?,
    // The bunch whose reports these are; null in the reports of a member.
    val bunch: AdminReceivedBunch?
)

/** What the head of the reports of a bunch tells (9.2.9). A bunch that was never suspended has no detail to read. */
data class AdminReceivedBunch(
    val bunchId: Long,
    val name: String?,
    val status: AdminAccountState,
    val deleted: Boolean,
    val adminNickname: String?,
    val memberCount: Int
)

data class AdminReceivedReport(
    val reportNo: Long,
    val type: ReportTargetType,
    val status: ReportStatus,
    val content: String?,
    val reason: BunchReportReason,
    val reporterBunchName: String?,
    val reporterNickname: String?,
    val reporterWithdrawn: Boolean,
    val reportedAt: Instant,
    val processedAt: Instant?,
    val result: AdminReceivedResult?,
    // Of a suspension.
    val period: SuspensionPeriod?
)
