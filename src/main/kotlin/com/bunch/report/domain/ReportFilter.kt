package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason

/** What the admin report list is narrowed by (admin specification 9.3.2). A null value narrows nothing. */
data class ReportFilter(
    val status: ReportStatus,
    val type: ReportTargetType?,
    val reason: BunchReportReason?,
    val query: String?,
    // Of the handled ones only (9.3.2 item 9).
    val result: ReportResult? = null
)
