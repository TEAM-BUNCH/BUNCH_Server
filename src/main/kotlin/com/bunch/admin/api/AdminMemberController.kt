package com.bunch.admin.api

import com.bunch.admin.api.support.AdminResponses
import com.bunch.admin.api.support.AdminResponses.noStore
import com.bunch.admin.application.AdminMemberSuspensionService
import com.bunch.admin.application.AdminReceivedReportService
import com.bunch.admin.application.AdminSuspendedDetailService
import com.bunch.admin.application.AdminSuspendedListService
import com.bunch.social.domain.BunchReportReason
import com.bunch.global.common.ApiResponse
import com.bunch.global.security.AdminPrincipal
import com.bunch.report.domain.ReportOwner
import com.bunch.report.domain.ReportStatus
import com.bunch.report.domain.SuspensionSort
import com.bunch.report.domain.SuspensionStatusFilter
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The members as BUNCH Admin manages them. The admin filter chain lets only an administrator in. */
@RestController
@RequestMapping("/api/v1/admin/members")
class AdminMemberController(
    private val suspensions: AdminMemberSuspensionService,
    private val lists: AdminSuspendedListService,
    private val details: AdminSuspendedDetailService,
    private val reports: AdminReceivedReportService
) {
    @GetMapping
    fun list(
        @RequestParam(defaultValue = "ALL")
        status: SuspensionStatusFilter,
        @RequestParam(required = false)
        query: String?,
        @RequestParam(defaultValue = "LATEST")
        sort: SuspensionSort,
        @RequestParam(defaultValue = "1")
        page: Int,
        @RequestParam(defaultValue = "20")
        size: Int
    ) = noStore(lists.members(status, query, sort, page, size))

    @GetMapping("/{memberId}")
    fun detail(
        @PathVariable
        memberId: Long
    ) = noStore(details.member(memberId))

    @GetMapping("/{memberId}/reports")
    fun reports(
        @PathVariable
        memberId: Long,
        @RequestParam(required = false)
        status: ReportStatus?,
        @RequestParam(required = false)
        reason: BunchReportReason?,
        @RequestParam(required = false)
        cursor: String?,
        @RequestParam(defaultValue = "20")
        size: Int
    ) = noStore(reports.list(ReportOwner.MEMBER, memberId, status, reason, cursor, size))

    @PostMapping("/{memberId}/suspension/release")
    fun release(
        @AuthenticationPrincipal
        admin: AdminPrincipal,
        @PathVariable
        memberId: Long
    ): ResponseEntity<ApiResponse<Unit?>> {
        suspensions.release(admin.adminId, memberId)
        return noStore(null)
    }
}
