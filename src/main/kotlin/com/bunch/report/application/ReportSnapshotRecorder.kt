package com.bunch.report.application

import com.bunch.report.domain.ReportSnapshotRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * Keeps what a report was about (admin specification 9.2.6 logic 2, 9.3.3). It is made in the transaction of the
 * report, so there is no report without it. A target that is gone leaves the content empty and the report keeps its
 * snapshot of who reported.
 *
 * Images are not kept: whether the files of a deleted target are held is not decided yet.
 */
@Component
class ReportSnapshotRecorder(
    private val snapshots: ReportSnapshotRepository,
    private val clock: Clock
) {
    /** The snapshot of a report of a bundle or a comment. Does nothing when the report has one. */
    @Transactional
    fun recordContentReport(
        reportId: Long,
        backfilled: Boolean = false
    ) {
        // A fill is not part of a request that already holds the member, so a withdrawal could run beside it. An
        // accepted report is left as it is: it holds bunch locks, and waiting for a member there could deadlock.
        if (backfilled) snapshots.lockContentMembers(reportId)
        if (snapshots.insertContentSnapshot(reportId, clock.instant(), backfilled)) {
            snapshots.insertContentMembers(reportId)
        }
    }

    /** The snapshot of a report of a bunch. Does nothing when the report has one. */
    @Transactional
    fun recordProfileReport(
        reportId: Long,
        backfilled: Boolean = false
    ) {
        if (backfilled) snapshots.lockProfileMembers(reportId)
        if (snapshots.insertProfileSnapshot(reportId, clock.instant(), backfilled)) {
            snapshots.insertProfileMembers(reportId)
        }
    }

    /**
     * Removes the nickname of a member who withdraws, as the account loses it. The text of the comments they wrote
     * is kept as the ground of the reports. The reports and the numbers stay.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun forgetMember(memberId: Long) {
        snapshots.forgetMember(memberId)
    }
}
