package com.bunch.admin.api

import com.bunch.admin.api.support.AdminResponses
import com.bunch.admin.api.support.AdminResponses.noStore
import com.bunch.admin.api.dto.AdminReportActionRequest
import com.bunch.admin.api.dto.AdminReportDetailResponse
import com.bunch.admin.api.dto.AdminSuspensionPreviewResponse
import com.bunch.admin.application.AdminReportActionService
import com.bunch.admin.application.AdminReportDetailService
import com.bunch.admin.application.AdminReportListService
import com.bunch.social.domain.BunchReportReason
import com.bunch.global.common.ApiResponse
import com.bunch.global.security.AdminPrincipal
import com.bunch.report.domain.ReportFilter
import com.bunch.report.domain.ReportSort
import com.bunch.report.domain.ReportResult
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.ReportTargetType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The reports as BUNCH Admin reads them. The admin filter chain lets only an administrator in. */
@RestController
@RequestMapping("/api/v1/admin/reports")
class AdminReportController(
    private val lists: AdminReportListService,
    private val details: AdminReportDetailService,
    private val actions: AdminReportActionService
) {
    @GetMapping
    fun list(
        @RequestParam(defaultValue = "RECEIVED")
        status: ReportStatus,
        @RequestParam(required = false)
        type: ReportTargetType?,
        @RequestParam(required = false)
        reason: BunchReportReason?,
        @RequestParam(required = false)
        query: String?,
        @RequestParam(required = false)
        result: ReportResult?,
        @RequestParam(defaultValue = "LATEST")
        sort: ReportSort,
        @RequestParam(defaultValue = "1")
        page: Int,
        @RequestParam(defaultValue = "20")
        size: Int
    ) = noStore(lists.list(ReportFilter(status, type, reason, query, result), sort, page, size))

    @GetMapping("/pending-count")
    fun pendingCount() = noStore(lists.pendingCount())

    @GetMapping("/{reportNo}")
    fun detail(
        @PathVariable
        reportNo: Long
    ): ResponseEntity<ApiResponse<AdminReportDetailResponse>> {
        details.startReview(reportNo)
        return noStore(details.detail(reportNo))
    }

    @GetMapping("/{reportNo}/history")
    fun history(
        @PathVariable
        reportNo: Long,
        @RequestParam(required = false)
        reason: BunchReportReason?
    ) = noStore(details.history(reportNo, reason))

    @PostMapping("/{reportNo}/actions")
    fun act(
        @AuthenticationPrincipal
        admin: AdminPrincipal,
        @PathVariable
        reportNo: Long,
        @RequestBody
        body: AdminReportActionRequest
    ): ResponseEntity<ApiResponse<Unit?>> {
        actions.act(admin.adminId, reportNo, body.action, body.memo, body.period)
        return noStore(null)
    }

    @GetMapping("/{reportNo}/suspension-preview")
    fun suspensionPreview(
        @PathVariable
        reportNo: Long
    ) = noStore(AdminSuspensionPreviewResponse(actions.suspensionPreview(reportNo)))

    @PostMapping("/{reportNo}/unhide")
    fun unhide(
        @AuthenticationPrincipal
        admin: AdminPrincipal,
        @PathVariable
        reportNo: Long
    ): ResponseEntity<ApiResponse<Unit?>> {
        actions.unhide(admin.adminId, reportNo)
        return noStore(null)
    }
}
