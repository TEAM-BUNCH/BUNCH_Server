package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import java.time.Instant

/** One line of the history of a target. The memo is for administrators only. */
data class ModerationEntry(
    val action: ModerationActionType,
    val reason: BunchReportReason?,
    val memo: String?,
    // Of a suspension: how long it was for.
    val period: SuspensionPeriod?,
    val createdAt: Instant
)

/** A suspension of a bunch or a member as it is now. [endsAt] is null for one for good. */
data class SuspensionRow(
    val period: SuspensionPeriod,
    val startedAt: Instant,
    val endsAt: Instant?
)
