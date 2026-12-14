package com.bunch.admin.api.dto

import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.SuspensionPeriod
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.ReportTargetType
import com.bunch.report.domain.ModerationEntry
import com.bunch.report.domain.ReportEntry
import com.bunch.report.domain.ReportSummary
import java.time.Instant

data class AdminReportListResponse(
    val items: List<ReportSummary>,
    val totalCount: Long,
    val statusCounts: Map<ReportStatus, Long>,
    val page: Int,
    val size: Int
)

data class AdminPendingReportResponse(
    val count: Long
)

/** What to do with a reported bundle, comment, reply or bunch, and a memo only administrators see. */
data class AdminReportActionRequest(
    val action: ModerationActionType,
    val memo: String? = null,
    // How long to suspend the bunch for; only with [ModerationActionType.SUSPEND] (9.3.12).
    val period: SuspensionPeriod? = null
)

data class AdminReportHistoryResponse(
    val reports: List<ReportEntry>
)

/** The detail of a reported target. One of [bundle], [comment] and [bunch] is set, by the type. */
data class AdminReportDetailResponse(
    val reportNo: Long,
    val type: ReportTargetType,
    val status: ReportStatus,
    val reportCount: Int,
    val receivedCount: Int,
    // Received and being reviewed. Opening the detail turns the received ones into reviewed ones.
    val unhandledCount: Int,
    val deleted: Boolean,
    val latestReport: ReportEntry,
    // What was done about the target, the latest first (9.3.8).
    val actions: List<ModerationEntry>,
    val bundle: AdminBundleTarget? = null,
    val comment: AdminCommentTarget? = null,
    val bunch: AdminBunchTarget? = null,
    // How many times the bunch (of a bundle or a bunch) or the writer (of a comment) was suspended (9.3.17). Null when
    // it is not shown: they are suspended now, or the report was closed by itself.
    val suspensionCount: Int? = null,
    // What was handled of the bunch (of a bundle) or the writer (of a comment), once it reached the limit (9.3.15,
    // 9.3.16).
    val accumulation: AdminAccumulation? = null
)

data class AdminBundleTarget(
    // The bunch of the bundle, to read its reports by (9.3.15); null when it is not known any more.
    val bunchId: Long?,
    val title: String?,
    val bunchName: String?,
    val bunchImageUrl: String?,
    val publishedAt: Instant?,
    val participantNicknames: List<String?>,
    val photoCount: Int?,
    val thumbnailUrls: List<String>,
    val hidden: Boolean,
    // The suspension the bunch of the bundle is under.
    val suspension: AdminSuspension?
)

data class AdminCommentTarget(
    val bundle: AdminBundleLine,
    val comments: List<AdminComment>,
    val otherReplyCount: Int?,
    // The suspension the writer of the reported comment is under.
    val authorSuspension: AdminSuspension?
)

data class AdminBundleLine(
    val title: String?,
    val bunchName: String?,
    val publishedAt: Instant?
)

/** The original comment, or the reported reply under it. */
data class AdminComment(
    val type: ReportTargetType,
    // Whose comment it is, which the reports of a member are counted by (9.3.16). Null when it is not known any more.
    val authorMemberId: Long?,
    val authorNickname: String?,
    val authorWithdrawn: Boolean,
    val authorImageUrl: String?,
    val bunchName: String?,
    val createdAt: Instant?,
    val content: String?,
    val reported: Boolean,
    val deleted: Boolean,
    val hidden: Boolean
)

data class AdminBunchTarget(
    val name: String?,
    val imageUrl: String?,
    val visibility: String?,
    val introduction: String?,
    val createdAt: Instant?,
    val memberCount: Int?,
    val bundleCount: Int?,
    val followerCount: Int?,
    val blockedByCount: Int?,
    val mainAdminNickname: String?,
    val suspension: AdminSuspension?
)

/** A suspension a bunch is under. [endsAt] is null for one for good. */
data class AdminSuspension(
    val period: SuspensionPeriod,
    val startedAt: Instant,
    val endsAt: Instant?
)

/** How many more reports a suspension would close, for the dialog that asks to be sure (9.3.18). */
data class AdminSuspensionPreviewResponse(
    val bulkCount: Int
)

/** The count of what was handled of a bunch or a writer, which is shown when it reaches [threshold] (9.3.14). */
data class AdminAccumulation(
    val count: Int,
    val threshold: Int,
    // The latest ones, at most three, and how many more there are.
    val recent: List<AdminAccumulationEntry>,
    val moreCount: Int,
    // What the writer, or the bunch, deleted after it was reported, over the same range (9.3.14 logic 6).
    val selfDeletedCount: Long
)

data class AdminAccumulationEntry(
    val processedAt: Instant,
    // BUNDLE, COMMENT or REPLY. A bundle has a [title], a comment or reply a [text].
    val type: ReportTargetType,
    val title: String?,
    val text: String?,
    // HIDE or DELETE.
    val action: ModerationActionType,
    val memo: String?
)
