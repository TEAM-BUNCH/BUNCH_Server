package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import java.time.Instant

/** One reported target, with the values of its latest report. */
data class ReportSummary(
    val reportNo: Long,
    val type: ReportTargetType,
    val preview: ReportPreview,
    // Of a comment or reply only. A writer who withdrew has no nickname and is told by the number.
    val authorMemberId: Long?,
    val authorNickname: String?,
    val authorWithdrawn: Boolean,
    val bunchName: String?,
    val reason: BunchReportReason,
    val reportCount: Int,
    val status: ReportStatus,
    val latestReportedAt: Instant,
    val deleted: Boolean
)

/** What of the target the list shows; the fields that are not of the type are null. */
data class ReportPreview(
    val text: String?,
    val bundleTitle: String?,
    val photoCount: Int?,
    val introduction: String?
)

/** One report of a target. */
data class ReportEntry(
    val reportNo: Long,
    val reason: BunchReportReason,
    val detail: String?,
    val reporterBunchName: String?,
    val reporterNickname: String?,
    // A reporter who withdrew is shown as a member who withdrew (9.3.3).
    val reporterWithdrawn: Boolean,
    val reportedAt: Instant,
    val status: ReportStatus,
    val reviewedAt: Instant?
)

/** Which target a report number belongs to. [kind] is the kind stored: BUNDLE, COMMENT or BUNCH. */
data class ReportTargetKey(
    val kind: String,
    val targetId: Long
)

/** The numbers of the reports of one target. */
data class ReportTargetState(
    val summary: ReportSummary,
    val receivedCount: Int,
    // Received and being reviewed: what handling the target would close.
    val unhandledCount: Int
)
