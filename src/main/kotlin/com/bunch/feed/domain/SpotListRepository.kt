package com.bunch.feed.domain

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant

/** The registered and the saved spots as one list (admin specification 9.4.2~9.4.4). */
@Repository
class SpotListRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    fun find(
        filter: SpotStatusFilter,
        field: SpotSearchField,
        query: String?,
        sort: SpotSort,
        now: Instant,
        limit: Int,
        offset: Long
    ): List<SpotListRow> {
        val parameters = parameters(now).addValue("limit", limit).addValue("offset", offset)
        val condition = condition(filter, field, query, parameters)
        val direction = if (sort == SpotSort.LATEST) "DESC" else "ASC"
        return jdbc.query(
            """$SPOTS SELECT spots.*, a.object_key, COALESCE(m.kok_bunches, 0) AS kok_bunches,
                    COALESCE(m.hidden_bunches, 0) AS hidden_bunches
                FROM spots
                LEFT JOIN image_assets a ON a.id = spots.photo_asset_id
                LEFT JOIN spot_metrics m ON m.advertisement_id = spots.id
                WHERE $condition
                ORDER BY spots.created_at $direction, spots.id $direction
                LIMIT :limit OFFSET :offset""",
            parameters
        ) { row, _ -> spot(row) }
    }

    fun count(
        filter: SpotStatusFilter,
        field: SpotSearchField,
        query: String?,
        now: Instant
    ): Long {
        val parameters = parameters(now)
        val condition = condition(filter, field, query, parameters)
        return requireNotNull(
            jdbc.queryForObject("$SPOTS SELECT count(*) FROM spots WHERE $condition", parameters, Long::class.java)
        )
    }

    /** How many spots are in each state. A state without a spot is not in the answer. */
    fun countByStatus(now: Instant): Map<SpotStatus, Long> = jdbc.query(
        "$SPOTS SELECT status, count(*) AS total FROM spots GROUP BY status",
        parameters(now)
    ) { row, _ -> SpotStatus.valueOf(row.getString("status")) to row.getLong("total") }.toMap()

    private fun parameters(now: Instant) = MapSqlParameterSource("now", Timestamp.from(now))

    private fun condition(
        filter: SpotStatusFilter,
        field: SpotSearchField,
        query: String?,
        parameters: MapSqlParameterSource
    ): String {
        val conditions = mutableListOf("TRUE")
        filter.status?.let {
            conditions += "status = :status"
            parameters.addValue("status", it.name)
        }
        query?.let {
            conditions += when (field) {
                SpotSearchField.ALL -> "(name ILIKE :query OR location_guide ILIKE :query)"
                SpotSearchField.NAME -> "name ILIKE :query"
                SpotSearchField.LOCATION_GUIDE -> "location_guide ILIKE :query"
            }
            // The characters that mean something in a pattern are searched as they are.
            val literal = it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            parameters.addValue("query", "%$literal%")
        }
        return conditions.joinToString(" AND ")
    }

    private fun spot(row: ResultSet): SpotListRow {
        val startsAt = row.getTimestamp("starts_at")?.toInstant()
        val endsAt = row.getTimestamp("ends_at")?.toInstant()
        return SpotListRow(
            id = row.getLong("id"),
            status = SpotStatus.valueOf(row.getString("status")),
            name = row.getString("name"),
            introduction = row.getString("introduction"),
            locationGuide = row.getString("location_guide"),
            photoKey = row.getString("object_key"),
            photoUrl = row.getString("photo_url"),
            startDate = startsAt?.let(SpotPeriod::firstDay) ?: row.getDate("starts_on")?.toLocalDate(),
            endDate = endsAt?.let(SpotPeriod::lastDay) ?: row.getDate("ends_on")?.toLocalDate(),
            createdAt = row.getTimestamp("created_at").toInstant(),
            kokBunches = row.getLong("kok_bunches"),
            hiddenBunches = row.getLong("hidden_bunches")
        )
    }

    private companion object {
        // The state of a registered spot is the one of [SpotStatus.registered].
        const val SPOTS = """WITH spots AS (
            SELECT id,
                CASE
                    WHEN NOT active OR (ends_at IS NOT NULL AND ends_at <= :now) THEN 'ENDED'
                    WHEN starts_at IS NOT NULL AND starts_at > :now THEN 'SCHEDULED'
                    ELSE 'LIVE'
                END AS status,
                name, introduction, location_guide, photo_asset_id, photo_url, starts_at, ends_at,
                CAST(NULL AS DATE) AS starts_on, CAST(NULL AS DATE) AS ends_on, created_at
            FROM feed_advertisements
            UNION ALL
            SELECT id, 'DRAFT', name, introduction, location_guide, photo_asset_id, NULL, NULL, NULL,
                starts_on, ends_on, created_at
            FROM spot_drafts
        )"""
    }
}
