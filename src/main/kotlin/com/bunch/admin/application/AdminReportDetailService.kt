package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminReportDetailResponse
import com.bunch.admin.api.dto.AdminReportHistoryResponse
import com.bunch.social.domain.BunchReportReason
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.report.domain.ModerationRepository
import com.bunch.report.domain.ReportQueryRepository
import com.bunch.report.domain.ReportTargetType
import com.bunch.report.domain.ReportTargetKey
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
class AdminReportDetailService(
    private val reports: ReportQueryRepository,
    private val targets: AdminReportTargetReader,
    private val accumulation: AdminAccumulationReader,
    private val moderation: ModerationRepository
) {
    /**
     * The detail of the target a report is about (admin specification 9.3.4, 9.3.8, 9.3.11). Any report number of the
     * target opens it.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun detail(reportNo: Long): AdminReportDetailResponse {
        val key = key(reportNo)
        val state = reports.findTarget(key) ?: notFound()
        val summary = state.summary
        val shown = accumulation.read(key, summary)
        val response = AdminReportDetailResponse(
            reportNo = summary.reportNo,
            type = summary.type,
            status = summary.status,
            reportCount = summary.reportCount,
            receivedCount = state.receivedCount,
            unhandledCount = state.unhandledCount,
            deleted = summary.deleted,
            latestReport = reports.findReports(key, null).first(),
            actions = moderation.findHistory(key.kind, key.targetId),
            suspensionCount = shown.suspensionCount,
            accumulation = shown.accumulation
        )

        return when (summary.type) {
            ReportTargetType.BUNDLE -> response.copy(bundle = targets.bundle(key, summary))
            ReportTargetType.BUNCH -> response.copy(bunch = targets.bunch(key, summary))
            ReportTargetType.COMMENT, ReportTargetType.REPLY ->
                response.copy(comment = targets.comment(key, summary))
        }
    }

    /**
     * Opening the detail turns the received reports of the target into reviewed ones (planning answer of 2026-12-02).
     * It commits before the detail is read, which reads in a snapshot of its own.
     */
    @Transactional
    fun startReview(reportNo: Long) {
        val key = key(reportNo)
        moderation.startReview(key.kind, key.targetId)
    }

    /** The reports of the same target, the latest first (9.3.6, 9.3.10, 9.3.13). */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun history(
        reportNo: Long,
        reason: BunchReportReason?
    ): AdminReportHistoryResponse = AdminReportHistoryResponse(reports.findReports(key(reportNo), reason))

    private fun key(reportNo: Long): ReportTargetKey = reports.findTargetKey(reportNo) ?: notFound()

    private fun notFound(): Nothing = throw BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
}
