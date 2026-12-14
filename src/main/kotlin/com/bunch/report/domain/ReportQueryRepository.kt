package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet

/**
 * Reads the reports of the two report tables as one, grouped by what was reported (admin specification 9.3.1 to 9.3.3).
 * A report is told by the number of its snapshot, which is one across both tables.
 */
@Repository
class ReportQueryRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** The targets that match, the page of them that is asked for. */
    fun findTargets(
        filter: ReportFilter,
        sort: ReportSort,
        limit: Int,
        offset: Long
    ): List<ReportSummary> {
        val parameters = MapSqlParameterSource()
        val condition = condition(filter, parameters)
        val direction = if (sort == ReportSort.LATEST) "DESC" else "ASC"
        parameters.addValue("limit", limit).addValue("offset", offset)
        return jdbc.query(
            "$VIEWS SELECT * FROM views WHERE $condition " +
                "ORDER BY reported_at $direction, latest_no $direction LIMIT :limit OFFSET :offset",
            parameters
        ) { row, _ -> summary(row) }
    }

    fun countTargets(filter: ReportFilter): Long {
        val parameters = MapSqlParameterSource()
        val condition = condition(filter, parameters)
        return jdbc.queryForObject(
            "$VIEWS SELECT count(*) FROM views WHERE $condition",
            parameters,
            Long::class.java
        )!!
    }

    /** The number of targets of each state, whatever the filters are. */
    fun countTargetsByStatus(): Map<ReportStatus, Long> = jdbc.query(
        "$VIEWS SELECT status, count(*) FROM targets GROUP BY status",
        MapSqlParameterSource()
    ) { row, _ -> ReportStatus.valueOf(row.getString(1)) to row.getLong(2) }.toMap()

    /** The number of reports that were not handled yet, not of targets (admin specification 9.2.1). */
    fun countReceivedReports(): Long = jdbc.queryForObject(
        """SELECT (SELECT count(*) FROM social_content_reports WHERE status = 'RECEIVED')
            + (SELECT count(*) FROM bunch_profile_reports WHERE status = 'RECEIVED')""",
        MapSqlParameterSource(),
        Long::class.java
    )!!

    fun findTargetKey(reportNo: Long): ReportTargetKey? = jdbc.query(
        "$VIEWS SELECT kind, target_id FROM reports WHERE report_no = :reportNo",
        MapSqlParameterSource("reportNo", reportNo)
    ) { row, _ -> ReportTargetKey(row.getString("kind"), row.getLong("target_id")) }.singleOrNull()

    fun findTarget(key: ReportTargetKey): ReportTargetState? = jdbc.query(
        "$VIEWS SELECT * FROM views WHERE kind = :kind AND target_id = :targetId",
        parameters(key)
    ) { row, _ ->
        ReportTargetState(summary(row), row.getInt("received_count"), row.getInt("unhandled_count"))
    }.singleOrNull()

    /** The reports of one target, the latest first. */
    fun findReports(
        key: ReportTargetKey,
        reason: BunchReportReason?
    ): List<ReportEntry> {
        val parameters = parameters(key)
        val byReason = if (reason == null) "" else "AND r.reason = :reason"
        reason?.let { parameters.addValue("reason", it.name) }
        return jdbc.query(
            """$VIEWS SELECT r.report_no, r.reason, r.detail, r.status, r.created_at, r.reviewed_at,
                    s.reporter_bunch_name, m.nickname,
                    coalesce(reporter.account_status = 'WITHDRAWN', FALSE) AS reporter_withdrawn
                FROM reports r
                JOIN report_snapshots s ON s.id = r.report_no
                LEFT JOIN report_snapshot_members m ON m.snapshot_id = s.id AND m.role = 'REPORTER'
                LEFT JOIN members reporter ON reporter.id = m.member_id
                WHERE r.kind = :kind AND r.target_id = :targetId $byReason
                ORDER BY r.created_at DESC, r.report_no DESC""",
            parameters
        ) { row, _ ->
            ReportEntry(
                reportNo = row.getLong("report_no"),
                reason = BunchReportReason.valueOf(row.getString("reason")),
                detail = row.getString("detail"),
                reporterBunchName = row.getString("reporter_bunch_name"),
                reporterNickname = row.getString("nickname"),
                reporterWithdrawn = row.getBoolean("reporter_withdrawn"),
                reportedAt = row.getTimestamp("created_at").toInstant(),
                status = ReportStatus.valueOf(row.getString("status")),
                reviewedAt = row.getTimestamp("reviewed_at")?.toInstant()
            )
        }
    }

    private fun parameters(key: ReportTargetKey) = MapSqlParameterSource()
        .addValue("kind", key.kind)
        .addValue("targetId", key.targetId)

    private fun condition(
        filter: ReportFilter,
        parameters: MapSqlParameterSource
    ): String {
        val conditions = mutableListOf("status = :status")
        parameters.addValue("status", filter.status.name)
        filter.type?.let {
            conditions += "type = :type"
            parameters.addValue("type", it.name)
        }
        filter.reason?.let {
            conditions += ":reason = ANY(reasons)"
            parameters.addValue("reason", it.name)
        }
        filter.result?.let {
            conditions += "result = :result"
            parameters.addValue("result", it.name)
        }
        filter.query?.let {
            conditions += "(author_nickname ILIKE :query OR bunch_name ILIKE :query)"
            // The characters that mean something in a pattern are searched as they are.
            val literal = it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            parameters.addValue("query", "%$literal%")
        }
        return conditions.joinToString(" AND ")
    }

    private fun summary(row: ResultSet) = ReportSummary(
        reportNo = row.getLong("latest_no"),
        type = ReportTargetType.valueOf(row.getString("type")),
        preview = ReportPreview(
            text = row.getString("preview_text"),
            bundleTitle = row.getString("bundle_title"),
            photoCount = row.getInt("photo_count").takeUnless { row.wasNull() },
            introduction = row.getString("introduction")
        ),
        authorMemberId = row.getLong("author_member_id").takeUnless { row.wasNull() },
        authorNickname = row.getString("author_nickname"),
        authorWithdrawn = row.getBoolean("author_withdrawn"),
        bunchName = row.getString("bunch_name"),
        reason = BunchReportReason.valueOf(row.getString("reason")),
        reportCount = row.getInt("report_count"),
        status = ReportStatus.valueOf(row.getString("status")),
        latestReportedAt = row.getTimestamp("reported_at").toInstant(),
        deleted = row.getBoolean("deleted")
    )

    private companion object {
        // A target has the state of its reports that are not handled first, then of those being looked at, and else
        // that of the report handled last. The result of a handled target is that of what was done last to it. The
        // one-line introduction of a bunch is that of the latest report (9.3.3 logic 5); what else is shown is what
        // there is now, and the stored value when it is gone. A comment its writer deleted is gone too: who wrote it is
        // shown as it was when reported.
        const val VIEWS = """
            WITH reports AS (
                SELECT s.id AS report_no, r.target_kind AS kind, r.target_id, r.reason, r.detail, r.status,
                    r.created_at, r.reviewed_at
                FROM social_content_reports r JOIN report_snapshots s ON s.content_report_id = r.id
                UNION ALL
                SELECT s.id, 'BUNCH', r.target_bunch_id, r.reason, r.detail, r.status, r.created_at, r.reviewed_at
                FROM bunch_profile_reports r JOIN report_snapshots s ON s.profile_report_id = r.id
            ),
            targets AS (
                SELECT kind, target_id, count(*) AS report_count,
                    count(*) FILTER (WHERE status = 'RECEIVED') AS received_count,
                    count(*) FILTER (WHERE status IN ('RECEIVED', 'REVIEWING')) AS unhandled_count,
                    CASE
                        WHEN bool_or(status = 'RECEIVED') THEN 'RECEIVED'
                        WHEN bool_or(status = 'REVIEWING') THEN 'REVIEWING'
                        ELSE (array_agg(status ORDER BY reviewed_at DESC NULLS LAST, created_at DESC,
                            report_no DESC))[1]
                    END AS status,
                    (array_agg(report_no ORDER BY created_at DESC, report_no DESC))[1] AS latest_no,
                    array_agg(DISTINCT reason) AS reasons
                FROM reports GROUP BY kind, target_id
            ),
            views AS (
                SELECT t.kind, t.target_id, t.report_count, t.received_count, t.unhandled_count, t.status,
                    t.latest_no, t.reasons,
                    latest.reason, latest.created_at AS reported_at,
                    CASE
                        WHEN t.kind <> 'COMMENT' THEN t.kind
                        WHEN c.id IS NOT NULL AND c.parent_id IS NOT NULL THEN 'REPLY'
                        WHEN c.id IS NULL AND (s.content ->> 'reply')::boolean THEN 'REPLY'
                        ELSE 'COMMENT'
                    END AS type,
                    CASE
                        WHEN t.kind <> 'COMMENT' THEN NULL
                        WHEN c.id IS NOT NULL AND c.deleted_at IS NULL THEN writer_member.nickname
                        ELSE stored.nickname
                    END AS author_nickname,
                    author.id AS author_member_id,
                    coalesce(author.account_status = 'WITHDRAWN', FALSE) AS author_withdrawn,
                    CASE t.kind
                        WHEN 'BUNDLE' THEN coalesce(owner.name, s.target_bunch_name)
                        WHEN 'COMMENT' THEN CASE
                            WHEN c.deleted_at IS NULL THEN coalesce(writer.name, s.target_bunch_name)
                            ELSE s.target_bunch_name
                        END
                        ELSE coalesce(target.name, s.target_bunch_name)
                    END AS bunch_name,
                    CASE t.kind
                        WHEN 'BUNDLE' THEN b.id IS NULL
                        WHEN 'COMMENT' THEN c.id IS NULL OR c.deleted_at IS NOT NULL
                        ELSE target.id IS NULL
                    END AS deleted,
                    CASE
                        WHEN t.kind <> 'COMMENT' THEN NULL
                        WHEN c.id IS NOT NULL AND c.deleted_at IS NULL THEN c.content
                        ELSE s.content ->> 'text'
                    END AS preview_text,
                    CASE WHEN t.kind = 'BUNDLE' THEN coalesce(b.title, s.content ->> 'title') END AS bundle_title,
                    CASE
                        WHEN t.kind <> 'BUNDLE' THEN NULL
                        WHEN b.id IS NULL THEN (s.content ->> 'photoCount')::int
                        ELSE (SELECT count(*)::int FROM bundle_photos p WHERE p.bundle_id = b.id)
                    END AS photo_count,
                    CASE WHEN t.kind = 'BUNCH' THEN nullif(s.content ->> 'introduction', '') END AS introduction,
                    CASE last_action.action
                        WHEN 'HIDE' THEN CASE
                            WHEN (b.hidden_at IS NOT NULL) OR (c.hidden_at IS NOT NULL AND c.deleted_at IS NULL)
                                THEN 'HIDDEN'
                        END
                        WHEN 'DELETE' THEN 'DELETED'
                        WHEN 'SUSPEND' THEN 'SUSPENDED'
                        WHEN 'SUSPEND_BULK' THEN 'SUSPENDED'
                        WHEN 'AUTHOR_DELETED' THEN 'AUTO'
                        WHEN 'AUTHOR_WITHDRAWN' THEN 'AUTO'
                    END AS result
                FROM targets t
                JOIN reports latest ON latest.report_no = t.latest_no
                JOIN report_snapshots s ON s.id = t.latest_no
                LEFT JOIN bundles b ON t.kind = 'BUNDLE' AND b.id = t.target_id
                LEFT JOIN bunches owner ON owner.id = b.bunch_id
                LEFT JOIN social_comments c ON t.kind = 'COMMENT' AND c.id = t.target_id
                LEFT JOIN bunches writer ON writer.id = c.acting_bunch_id
                LEFT JOIN members writer_member ON writer_member.id = c.author_member_id
                LEFT JOIN report_snapshot_members stored ON stored.snapshot_id = s.id AND stored.role = 'AUTHOR'
                LEFT JOIN members author ON t.kind = 'COMMENT'
                    AND author.id = coalesce(c.author_member_id, stored.member_id)
                LEFT JOIN bunches target ON t.kind = 'BUNCH' AND target.id = t.target_id
                LEFT JOIN LATERAL (
                    SELECT a.action FROM moderation_actions a
                    WHERE a.target_kind = t.kind AND a.target_id = t.target_id AND a.action <> 'SUSPEND_RELEASE'
                    ORDER BY a.created_at DESC, a.id DESC LIMIT 1
                ) last_action ON TRUE
            )"""
    }
}
