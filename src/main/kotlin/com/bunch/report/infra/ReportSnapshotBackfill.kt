package com.bunch.report.infra

import com.bunch.report.application.ReportSnapshotRecorder
import com.bunch.report.domain.ReportSnapshotRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * Fills in the snapshots of the reports that have none, from what is still there: those accepted before snapshots were
 * made, and those an older version of the application accepts while a deployment overlaps. They are marked as filled
 * in, as the values are not those of the time of the report.
 */
@Component
class ReportSnapshotBackfill(
    private val snapshots: ReportSnapshotRepository,
    private val recorder: ReportSnapshotRecorder
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // At the start, and then from time to time. Scheduling is switched on by SchedulingConfig.
    @EventListener(ApplicationReadyEvent::class)
    @Scheduled(
        fixedDelayString = "\${report.snapshot-backfill.interval-ms:60000}",
        initialDelayString = "\${report.snapshot-backfill.interval-ms:60000}"
    )
    fun poll() {
        try {
            run()
        } catch (ex: Exception) {
            // The next run tries again. The message may carry what was reported.
            logger.warn("Report snapshot backfill failed: {}", ex.javaClass.simpleName)
        }
    }

    /** Returns how many reports had no snapshot. */
    fun run(): Int {
        val content = snapshots.findContentReportsWithoutSnapshot()
        content.forEach { recorder.recordContentReport(it, backfilled = true) }
        val profile = snapshots.findProfileReportsWithoutSnapshot()
        profile.forEach { recorder.recordProfileReport(it, backfilled = true) }

        val count = content.size + profile.size
        if (count > 0) logger.info("Report snapshots filled in: {}", count)
        return count
    }
}
