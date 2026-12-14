package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminPendingReportResponse
import com.bunch.admin.api.dto.AdminReportListResponse
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.report.domain.ReportFilter
import com.bunch.report.domain.ReportQueryRepository
import com.bunch.report.domain.ReportSort
import com.bunch.report.domain.ReportStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
class AdminReportListService(
    private val reports: ReportQueryRepository
) {
    /** The list of the reported targets (admin specification 9.3.1 to 9.3.3). The pages are numbered from 1. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        filter: ReportFilter,
        sort: ReportSort,
        page: Int,
        size: Int
    ): AdminReportListResponse {
        val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
        // The result is told of only in the tab of the handled ones (9.3.2 item 9).
        if (filter.result != null && filter.status != ReportStatus.ACTIONED) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        if (page < 1 || size !in 1..MAX_SIZE || (query?.length ?: 0) > MAX_QUERY_LENGTH) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        val searched = filter.copy(query = query)
        val counts = reports.countTargetsByStatus()

        return AdminReportListResponse(
            items = reports.findTargets(searched, sort, size, (page - 1L) * size),
            totalCount = reports.countTargets(searched),
            statusCounts = ReportStatus.entries.associateWith { counts[it] ?: 0L },
            page = page,
            size = size
        )
    }

    /** The reports that were not handled yet, for the badge of the side bar (9.2.1). */
    @Transactional(readOnly = true)
    fun pendingCount(): AdminPendingReportResponse = AdminPendingReportResponse(reports.countReceivedReports())

    private companion object {
        const val MAX_SIZE = 100
        const val MAX_QUERY_LENGTH = 50
    }
}
