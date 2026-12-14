package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant

/**
 * The members and bunches that were ever suspended, one row for each with their latest suspension (admin specification
 * 9.2.3, 9.2.7). Those whose records were purged are not among them (9.3.21 logic 2).
 */
@Repository
class SuspensionListRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    fun findMembers(
        status: SuspensionStatusFilter,
        query: String?,
        sort: SuspensionSort,
        now: Instant,
        limit: Int,
        offset: Long
    ): List<SuspendedMemberRow> {
        val parameters = MapSqlParameterSource("limit", limit).addValue("offset", offset)
        val condition = condition(status, query, now, parameters)
        return jdbc.query(
            "$MEMBERS SELECT * FROM views WHERE $condition ORDER BY ${order(status, sort)} " +
                "LIMIT :limit OFFSET :offset",
            parameters
        ) { row, _ -> member(row) }
    }

    fun countMembers(
        status: SuspensionStatusFilter,
        query: String?,
        now: Instant
    ): Long = count(MEMBERS, status, query, now)

    fun findBunches(
        status: SuspensionStatusFilter,
        query: String?,
        sort: SuspensionSort,
        now: Instant,
        limit: Int,
        offset: Long
    ): List<SuspendedBunchRow> {
        val parameters = MapSqlParameterSource("limit", limit).addValue("offset", offset)
        val condition = condition(status, query, now, parameters)
        return jdbc.query(
            "$BUNCHES SELECT * FROM views WHERE $condition ORDER BY ${order(status, sort)} " +
                "LIMIT :limit OFFSET :offset",
            parameters
        ) { row, _ -> bunch(row) }
    }

    fun countBunches(
        status: SuspensionStatusFilter,
        query: String?,
        now: Instant
    ): Long = count(BUNCHES, status, query, now)

    private fun count(
        views: String,
        status: SuspensionStatusFilter,
        query: String?,
        now: Instant
    ): Long {
        val parameters = MapSqlParameterSource()
        val condition = condition(status, query, now, parameters)
        return jdbc.queryForObject("$views SELECT count(*) FROM views WHERE $condition", parameters, Long::class.java)!!
    }

    private fun condition(
        status: SuspensionStatusFilter,
        query: String?,
        now: Instant,
        parameters: MapSqlParameterSource
    ): String {
        parameters.addValue("now", Timestamp.from(now))
        val conditions = mutableListOf(
            when (status) {
                SuspensionStatusFilter.ALL -> "TRUE"
                SuspensionStatusFilter.SUSPENDED -> "released IS NULL"
                SuspensionStatusFilter.RELEASED -> "released IS NOT NULL"
            }
        )
        query?.let {
            conditions += "name ILIKE :query"
            // The characters that mean something in a pattern are searched as they are.
            val literal = it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            parameters.addValue("query", "%$literal%")
        }
        return conditions.joinToString(" AND ")
    }

    private fun order(
        status: SuspensionStatusFilter,
        sort: SuspensionSort
    ): String = when {
        sort == SuspensionSort.RELEASE_SOON -> "ends_at ASC NULLS LAST, owner_id"
        status == SuspensionStatusFilter.RELEASED -> "released DESC, owner_id DESC"
        else -> "started_at DESC, owner_id DESC"
    }

    private fun member(row: ResultSet) = SuspendedMemberRow(
        memberId = row.getLong("owner_id"),
        nickname = row.getString("name"),
        withdrawn = row.getBoolean("withdrawn"),
        bunchName = row.getString("bunch_name"),
        bunchCount = row.getInt("bunch_count"),
        startedAt = row.getTimestamp("started_at").toInstant(),
        reason = row.getString("reason")?.let(BunchReportReason::valueOf),
        period = SuspensionPeriod.valueOf(row.getString("period")),
        endsAt = row.getTimestamp("ends_at")?.toInstant(),
        releasedAt = row.getTimestamp("released")?.toInstant()
    )

    private fun bunch(row: ResultSet) = SuspendedBunchRow(
        bunchId = row.getLong("owner_id"),
        name = row.getString("name"),
        adminNickname = row.getString("admin_nickname"),
        deleted = row.getBoolean("deleted"),
        startedAt = row.getTimestamp("started_at").toInstant(),
        reason = row.getString("reason")?.let(BunchReportReason::valueOf),
        period = SuspensionPeriod.valueOf(row.getString("period")),
        endsAt = row.getTimestamp("ends_at")?.toInstant(),
        releasedAt = row.getTimestamp("released")?.toInstant()
    )

    private companion object {
        // When the suspension of `l` was over, or null while it is not: its release, or its end when that came first.
        const val RELEASED = """CASE
                    WHEN l.released_at IS NULL AND (l.ends_at IS NULL OR l.ends_at > :now) THEN NULL
                    ELSE least(l.released_at, l.ends_at)
                END AS released"""

        const val MEMBERS = """
            WITH latest AS (
                SELECT DISTINCT ON (member_id) * FROM member_suspensions
                ORDER BY member_id, started_at DESC, id DESC
            ),
            views AS (
                SELECT l.member_id AS owner_id, l.started_at, l.ends_at, l.period, l.reason, $RELEASED,
                    m.nickname AS name, m.account_status = 'WITHDRAWN' AS withdrawn,
                    (SELECT b.name FROM bunch_memberships s JOIN bunches b ON b.id = s.bunch_id
                        WHERE s.member_id = l.member_id AND s.status = 'ACTIVE'
                        ORDER BY s.joined_at, s.id LIMIT 1) AS bunch_name,
                    (SELECT count(*)::int FROM bunch_memberships s
                        WHERE s.member_id = l.member_id AND s.status = 'ACTIVE') AS bunch_count
                FROM latest l JOIN members m ON m.id = l.member_id
            )"""

        const val BUNCHES = """
            WITH latest AS (
                SELECT DISTINCT ON (bunch_id) * FROM bunch_suspensions
                ORDER BY bunch_id, started_at DESC, id DESC
            ),
            views AS (
                SELECT l.bunch_id AS owner_id, l.started_at, l.ends_at, l.period, l.reason, $RELEASED,
                    coalesce(b.name, (SELECT s.target_bunch_name FROM report_snapshots s
                        WHERE s.target_bunch_id = l.bunch_id AND s.target_bunch_name IS NOT NULL
                        ORDER BY s.captured_at DESC, s.id DESC LIMIT 1)) AS name,
                    b.id IS NULL AS deleted,
                    (SELECT m.nickname FROM bunch_memberships s JOIN members m ON m.id = s.member_id
                        WHERE s.bunch_id = l.bunch_id AND s.status = 'ACTIVE' AND s.role = 'OWNER'
                        ORDER BY s.role_granted_at, s.id LIMIT 1) AS admin_nickname
                FROM latest l LEFT JOIN bunches b ON b.id = l.bunch_id
            )"""
    }
}
