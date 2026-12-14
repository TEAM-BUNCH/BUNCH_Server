package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminAccumulation
import com.bunch.admin.api.dto.AdminAccumulationEntry
import com.bunch.report.domain.AccumulationRepository
import com.bunch.report.domain.BunchSuspensionRepository
import com.bunch.report.domain.MemberSuspensionRepository
import com.bunch.report.domain.ModerationActionType
import com.bunch.report.domain.ModerationRepository
import com.bunch.report.domain.ReceivedReportRepository
import com.bunch.report.domain.ReportOwner
import com.bunch.report.domain.ReportTargetRepository
import com.bunch.report.domain.ReportTargetType
import com.bunch.report.domain.CountedContentRow
import com.bunch.report.domain.ReportSummary
import com.bunch.report.domain.ReportTargetKey
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * What the detail of a report tells of the bunch or the writer it is about: how often they were suspended (9.3.17) and
 * what was handled of them lately (9.3.14 to 9.3.16). A bunch is the one of a bundle, and a writer the one of the
 * reported comment or reply; the reports of a bunch have no count.
 */
@Component
class AdminAccumulationReader(
    private val accumulation: AccumulationRepository,
    private val targets: ReportTargetRepository,
    private val suspensions: BunchSuspensionRepository,
    private val memberSuspensions: MemberSuspensionRepository,
    private val moderation: ModerationRepository,
    private val received: ReceivedReportRepository,
    private val clock: Clock
) {
    /** What is shown; both are null when nothing is, because they are suspended now or the report closed by itself. */
    class Shown(
        val suspensionCount: Int?,
        val accumulation: AdminAccumulation?
    )

    fun read(
        key: ReportTargetKey,
        summary: ReportSummary
    ): Shown {
        // A report that was closed by its writer, a withdrawal or the deletion of a bunch cannot be handled any more.
        val last = moderation.findHistory(key.kind, key.targetId).firstOrNull()?.action
        if (last == ModerationActionType.AUTHOR_DELETED || last == ModerationActionType.AUTHOR_WITHDRAWN) return NOTHING
        val now = clock.instant()

        return when (key.kind) {
            BUNDLE -> bunchOf(key, summary)?.let { bunch(it, now) } ?: NOTHING
            BUNCH -> bunch(key.targetId, now, counted = false)
            else -> writerOf(key, summary)?.let { writer(it, now) } ?: NOTHING
        }
    }

    /** How many bundles of a bunch are counted at [now], which a suspension of it keeps (9.2.8 logic 2). */
    fun countedBundles(
        bunchId: Long,
        now: Instant
    ): Int {
        val since = since(now, accumulation.findLastBunchSuspensionEnd(bunchId, now))
        return accumulation.findBundlesOfBunch(bunchId, since).size
    }

    private fun bunch(
        bunchId: Long,
        now: Instant,
        counted: Boolean = true
    ): Shown {
        if (suspensions.findActive(bunchId, now) != null) return NOTHING
        val times = accumulation.countBunchSuspensions(bunchId)
        if (!counted) return Shown(times, null)

        val since = since(now, accumulation.findLastBunchSuspensionEnd(bunchId, now))
        val counted = shown(accumulation.findBundlesOfBunch(bunchId, since), ReportTargetType.BUNDLE) {
            received.countSelfDeleted(ReportOwner.BUNCH, bunchId, since, now)
        }
        return Shown(times, counted)
    }

    private fun writer(
        memberId: Long,
        now: Instant
    ): Shown {
        // A member who withdrew has no count (9.3.16), and one who is suspended now has none shown (9.3.17).
        if (!memberSuspensions.isActiveAccount(memberId) || memberSuspensions.findActive(memberId, now) != null) {
            return NOTHING
        }
        val times = accumulation.countMemberSuspensions(memberId)
        val since = since(now, accumulation.findLastMemberSuspensionEnd(memberId, now))
        val counted = shown(accumulation.findCommentsOfMember(memberId, since), ReportTargetType.COMMENT) {
            received.countSelfDeleted(ReportOwner.MEMBER, memberId, since, now)
        }
        return Shown(times, counted)
    }

    // The count starts again when a suspension ends (9.3.14 logic 4), and looks back 90 days as the screen says.
    private fun since(
        now: Instant,
        lastEnd: Instant?
    ): Instant {
        val window = now.minus(Duration.ofDays(WINDOW_DAYS))
        return if (lastEnd != null && lastEnd.isAfter(window)) lastEnd else window
    }

    private fun shown(
        rows: List<CountedContentRow>,
        type: ReportTargetType,
        selfDeleted: () -> Long
    ): AdminAccumulation? {
        if (rows.size < THRESHOLD) return null

        return AdminAccumulation(
            count = rows.size,
            threshold = THRESHOLD,
            recent = rows.take(RECENT).map { entry(it, type) },
            moreCount = rows.size - minOf(rows.size, RECENT),
            selfDeletedCount = selfDeleted()
        )
    }

    private fun entry(
        row: CountedContentRow,
        type: ReportTargetType
    ): AdminAccumulationEntry {
        if (type == ReportTargetType.BUNDLE) {
            return AdminAccumulationEntry(
                row.processedAt, type, accumulation.findBundleTitle(row.targetId), null, row.action, row.memo
            )
        }
        val line = accumulation.findCommentLine(row.targetId)
        val kind = if (line?.reply == true) ReportTargetType.REPLY else ReportTargetType.COMMENT
        return AdminAccumulationEntry(row.processedAt, kind, null, line?.text, row.action, row.memo)
    }

    private fun bunchOf(
        key: ReportTargetKey,
        summary: ReportSummary
    ): Long? = targets.findBundle(key.targetId)?.bunchId ?: targets.findSnapshot(summary.reportNo)?.targetBunchId

    private fun writerOf(
        key: ReportTargetKey,
        summary: ReportSummary
    ): Long? = targets.findComment(key.targetId)?.authorMemberId
        ?: targets.findSnapshot(summary.reportNo)?.members?.firstOrNull { it.role == "AUTHOR" }?.memberId

    private companion object {
        val NOTHING = Shown(null, null)
        const val BUNDLE = "BUNDLE"
        const val BUNCH = "BUNCH"
        const val THRESHOLD = 3
        const val RECENT = 3
        const val WINDOW_DAYS = 90L
    }
}
