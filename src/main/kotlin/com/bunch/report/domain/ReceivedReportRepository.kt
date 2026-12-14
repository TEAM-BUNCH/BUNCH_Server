package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant

/**
 * The reports a member or a bunch received (admin specification 9.2.4, 9.2.5, 9.2.8, 9.2.9), one for each report. What
 * was reported is shown as it was stored with the report.
 */
@Repository
class ReceivedReportRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    fun count(
        owner: ReportOwner,
        ownerId: Long
    ): ReceivedReportCounts {
        val parameters = MapSqlParameterSource("ownerId", ownerId)
        val byStatus = jdbc.query(
            "SELECT r.status, count(*) FROM ${from(owner)} GROUP BY r.status",
            parameters
        ) { row, _ -> ReportStatus.valueOf(row.getString(1)) to row.getLong(2) }.toMap()
        val duplicate = jdbc.queryForObject(
            "SELECT count(*) - count(DISTINCT (r.reporter_bunch_id, r.target_id)) FROM ${from(owner)}",
            parameters,
            Long::class.java
        )!!
        return ReceivedReportCounts(byStatus.values.sum(), byStatus, duplicate)
    }

    /** The reports before the one of [beforeAt] and [beforeNo], the latest first. */
    fun find(
        owner: ReportOwner,
        ownerId: Long,
        status: ReportStatus?,
        reason: BunchReportReason?,
        beforeAt: Instant?,
        beforeNo: Long?,
        limit: Int
    ): List<ReceivedReportRow> {
        val parameters = MapSqlParameterSource("ownerId", ownerId).addValue("limit", limit)
        val conditions = mutableListOf("TRUE")
        status?.let {
            conditions += "r.status = :status"
            parameters.addValue("status", it.name)
        }
        reason?.let {
            conditions += "r.reason = :reason"
            parameters.addValue("reason", it.name)
        }
        if (beforeAt != null && beforeNo != null) {
            conditions += "(r.created_at, s.id) < (:beforeAt, :beforeNo)"
            parameters.addValue("beforeAt", Timestamp.from(beforeAt)).addValue("beforeNo", beforeNo)
        }
        // What was done when the report was handled: it is noted for the target at the same time.
        return jdbc.query(
            """SELECT s.id AS report_no, coalesce((s.content ->> 'reply')::boolean, FALSE) AS reply, r.status,
                    coalesce(s.content ->> 'text', s.content ->> 'title') AS content, r.reason, r.created_at,
                    r.reviewed_at, s.reporter_bunch_name, reporter.nickname,
                    coalesce(account.account_status = 'WITHDRAWN', FALSE) AS reporter_withdrawn,
                    done.action, done.period
                FROM ${from(owner)}
                LEFT JOIN report_snapshot_members reporter ON reporter.snapshot_id = s.id AND reporter.role = 'REPORTER'
                LEFT JOIN members account ON account.id = reporter.member_id
                LEFT JOIN LATERAL (
                    SELECT a.action, a.period FROM moderation_actions a
                    WHERE r.status IN ('ACTIONED', 'DISMISSED') AND a.target_kind = r.target_kind
                        AND a.target_id = r.target_id AND a.created_at = r.reviewed_at
                    ORDER BY a.id DESC LIMIT 1
                ) done ON TRUE
                WHERE ${conditions.joinToString(" AND ")}
                ORDER BY r.created_at DESC, s.id DESC LIMIT :limit""",
            parameters
        ) { row, _ -> report(row) }
    }

    /**
     * How many reported contents their writer, or the bunch of a bundle, deleted from [since] and before [until]
     * (9.3.14 logic 6). A content counts once.
     */
    fun countSelfDeleted(
        owner: ReportOwner,
        ownerId: Long,
        since: Instant,
        until: Instant
    ): Long {
        val owned = if (owner == ReportOwner.MEMBER) {
            "a.target_kind = 'COMMENT' AND a.target_member_id = :ownerId"
        } else {
            "a.target_kind = 'BUNDLE' AND a.target_id IN (SELECT r.target_id FROM ${from(owner)})"
        }
        return jdbc.queryForObject(
            """SELECT count(DISTINCT a.target_id) FROM moderation_actions a
                WHERE a.action = 'AUTHOR_DELETED' AND a.self_deleted AND $owned
                    AND a.created_at >= :since AND a.created_at < :until""",
            MapSqlParameterSource("ownerId", ownerId)
                .addValue("since", Timestamp.from(since))
                .addValue("until", Timestamp.from(until)),
            Long::class.java
        )!!
    }

    // `r` is a report and `s` its snapshot.
    private fun from(owner: ReportOwner): String = if (owner == ReportOwner.MEMBER) {
        """social_content_reports r JOIN report_snapshots s ON s.content_report_id = r.id
            JOIN report_snapshot_members writer ON writer.snapshot_id = s.id AND writer.role = 'AUTHOR'
                AND writer.member_id = :ownerId AND r.target_kind = 'COMMENT'"""
    } else {
        """social_content_reports r JOIN report_snapshots s ON s.content_report_id = r.id
            AND s.target_bunch_id = :ownerId AND r.target_kind = 'BUNDLE'"""
    }

    private fun report(row: ResultSet) = ReceivedReportRow(
        reportNo = row.getLong("report_no"),
        reply = row.getBoolean("reply"),
        status = ReportStatus.valueOf(row.getString("status")),
        content = row.getString("content"),
        reason = BunchReportReason.valueOf(row.getString("reason")),
        reporterBunchName = row.getString("reporter_bunch_name"),
        reporterNickname = row.getString("nickname"),
        reporterWithdrawn = row.getBoolean("reporter_withdrawn"),
        reportedAt = row.getTimestamp("created_at").toInstant(),
        processedAt = row.getTimestamp("reviewed_at")?.toInstant(),
        action = row.getString("action")?.let(ModerationActionType::valueOf),
        period = row.getString("period")?.let(SuspensionPeriod::valueOf)
    )
}
