package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/** The suspensions of bunches (admin specification 9.3.12, 9.3.20). */
@Repository
class BunchSuspensionRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** The suspension a bunch is under at [now], or null. It is not over until its end or until it is released. */
    fun findActive(
        bunchId: Long,
        now: Instant
    ): SuspensionRow? = jdbc.query(
        """SELECT period, started_at, ends_at FROM bunch_suspensions
            WHERE bunch_id = :bunchId AND released_at IS NULL AND (ends_at IS NULL OR ends_at > :now)""",
        MapSqlParameterSource("bunchId", bunchId).addValue("now", Timestamp.from(now))
    ) { row, _ ->
        SuspensionRow(
            period = SuspensionPeriod.valueOf(row.getString("period")),
            startedAt = row.getTimestamp("started_at").toInstant(),
            endsAt = row.getTimestamp("ends_at")?.toInstant()
        )
    }.singleOrNull()

    /** Suspends a bunch from [startedAt]. A suspension of it that is over by its time but not closed is closed. */
    fun suspend(
        bunchId: Long,
        period: SuspensionPeriod,
        startedAt: Instant,
        reason: BunchReportReason?,
        memo: String?,
        adminId: Long,
        countedBundles: Int
    ): Long {
        val parameters = MapSqlParameterSource("bunchId", bunchId)
            .addValue("period", period.name)
            .addValue("startedAt", Timestamp.from(startedAt))
            .addValue("endsAt", period.endsAt(startedAt)?.let(Timestamp::from))
            .addValue("reason", reason?.name)
            .addValue("memo", memo)
            .addValue("adminId", adminId)
            .addValue("countedBundles", countedBundles)
        jdbc.update(
            "UPDATE bunch_suspensions SET released_at = :startedAt, " +
                "release_notified_at = COALESCE(release_notified_at, :startedAt) " +
                "WHERE bunch_id = :bunchId AND released_at IS NULL",
            parameters
        )
        return jdbc.queryForObject(
            """INSERT INTO bunch_suspensions
                    (bunch_id, period, started_at, ends_at, reason, memo, admin_id, counted_bundles)
                VALUES (:bunchId, :period, :startedAt, :endsAt, :reason, :memo, :adminId, :countedBundles)
                RETURNING id""",
            parameters,
            Long::class.java
        )!!
    }

    /** Releases the suspension a bunch is under at [now]. Returns the suspension ID, or null when there is none. */
    fun release(
        bunchId: Long,
        now: Instant,
        adminId: Long
    ): Long? = jdbc.query(
        """UPDATE bunch_suspensions
            SET released_at = :now,
                released_by = :adminId,
                release_notified_at = :now
            WHERE bunch_id = :bunchId
              AND released_at IS NULL
              AND release_notified_at IS NULL
              AND (ends_at IS NULL OR ends_at > :now)
            RETURNING id""",
        MapSqlParameterSource("bunchId", bunchId)
            .addValue("now", Timestamp.from(now))
            .addValue("adminId", adminId)
    ) { row, _ -> row.getLong("id") }.singleOrNull()

    /** Atomically claims expired suspensions that have not had a release push enqueued yet. */
    fun claimExpiredForReleasePush(
        now: Instant,
        limit: Int
    ): List<ExpiredBunchSuspension> = jdbc.query(
        """UPDATE bunch_suspensions
            SET release_notified_at = :now
            WHERE id IN (
                SELECT id
                FROM bunch_suspensions
                WHERE released_at IS NULL
                  AND ends_at IS NOT NULL
                  AND ends_at <= :now
                  AND release_notified_at IS NULL
                ORDER BY ends_at ASC, id ASC
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            RETURNING id, bunch_id""",
        MapSqlParameterSource("now", Timestamp.from(now)).addValue("limit", limit)
    ) { row, _ ->
        ExpiredBunchSuspension(
            id = row.getLong("id"),
            bunchId = row.getLong("bunch_id")
        )
    }
}
