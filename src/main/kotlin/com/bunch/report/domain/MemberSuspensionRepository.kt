package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant

/** The suspensions of members (admin specification 9.3.9, 9.3.20). */
@Repository
class MemberSuspensionRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** The suspension a member is under at [now], or null. It is not over until its end or until it is released. */
    fun findActive(
        memberId: Long,
        now: Instant
    ): SuspensionRow? = jdbc.query(
        """SELECT period, started_at, ends_at FROM member_suspensions
            WHERE member_id = :memberId AND released_at IS NULL AND (ends_at IS NULL OR ends_at > :now)""",
        MapSqlParameterSource("memberId", memberId).addValue("now", Timestamp.from(now))
    ) { row, _ ->
        SuspensionRow(
            period = SuspensionPeriod.valueOf(row.getString("period")),
            startedAt = row.getTimestamp("started_at").toInstant(),
            endsAt = row.getTimestamp("ends_at")?.toInstant()
        )
    }.singleOrNull()

    /** Whether the member is there and has not withdrawn; a member who withdrew cannot be suspended (9.3.20). */
    fun isActiveAccount(memberId: Long): Boolean = jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM members WHERE id = :id AND account_status <> 'WITHDRAWN')",
        MapSqlParameterSource("id", memberId),
        Boolean::class.java
    )!!

    /**
     * Whether the member has withdrawn, or null when there is no such member. The member's row stays locked until the
     * caller's transaction ends, so a withdrawal cannot come in between this check and what is done after it: the
     * withdrawal locks the same row first.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun isWithdrawn(memberId: Long): Boolean? = jdbc.query(
        "SELECT account_status = 'WITHDRAWN' FROM members WHERE id = :id FOR UPDATE",
        MapSqlParameterSource("id", memberId)
    ) { row, _ -> row.getBoolean(1) }.singleOrNull()

    /** Suspends a member from [startedAt]. A suspension of them that is over by its time but not closed is closed. */
    fun suspend(
        memberId: Long,
        period: SuspensionPeriod,
        startedAt: Instant,
        reason: BunchReportReason?,
        memo: String?,
        adminId: Long
    ): Long {
        val parameters = MapSqlParameterSource("memberId", memberId)
            .addValue("period", period.name)
            .addValue("startedAt", Timestamp.from(startedAt))
            .addValue("endsAt", period.endsAt(startedAt)?.let(Timestamp::from))
            .addValue("reason", reason?.name)
            .addValue("memo", memo)
            .addValue("adminId", adminId)
        jdbc.update(
            "UPDATE member_suspensions SET released_at = :startedAt, " +
                "release_notified_at = COALESCE(release_notified_at, :startedAt) " +
                "WHERE member_id = :memberId AND released_at IS NULL",
            parameters
        )
        return jdbc.queryForObject(
            """INSERT INTO member_suspensions (member_id, period, started_at, ends_at, reason, memo, admin_id)
                VALUES (:memberId, :period, :startedAt, :endsAt, :reason, :memo, :adminId)
                RETURNING id""",
            parameters,
            Long::class.java
        )!!
    }

    /** Releases the suspension a member is under at [now]. Returns the suspension ID, or null when there is none. */
    fun release(
        memberId: Long,
        now: Instant,
        adminId: Long
    ): Long? = jdbc.query(
        """UPDATE member_suspensions
            SET released_at = :now,
                released_by = :adminId,
                release_notified_at = :now
            WHERE member_id = :memberId
              AND released_at IS NULL
              AND release_notified_at IS NULL
              AND (ends_at IS NULL OR ends_at > :now)
            RETURNING id""",
        MapSqlParameterSource("memberId", memberId)
            .addValue("now", Timestamp.from(now))
            .addValue("adminId", adminId)
    ) { row, _ -> row.getLong("id") }.singleOrNull()

    /**
     * Notes that a member withdrew at [now], on the suspension for good they are under: it is kept a year from then.
     * One for a time is not noted, as it is kept a year from its own end.
     */
    fun noteWithdrawal(
        memberId: Long,
        now: Instant
    ): Int = jdbc.update(
        """UPDATE member_suspensions SET withdrawn_seen_at = :now
            WHERE member_id = :memberId AND released_at IS NULL AND ends_at IS NULL AND withdrawn_seen_at IS NULL""",
        MapSqlParameterSource("memberId", memberId).addValue("now", Timestamp.from(now))
    )

    /** Atomically claims expired suspensions that have not had a release push enqueued yet. */
    fun claimExpiredForReleasePush(
        now: Instant,
        limit: Int
    ): List<ExpiredMemberSuspension> = jdbc.query(
        """UPDATE member_suspensions
            SET release_notified_at = :now
            WHERE id IN (
                SELECT id
                FROM member_suspensions
                WHERE released_at IS NULL
                  AND ends_at IS NOT NULL
                  AND ends_at <= :now
                  AND release_notified_at IS NULL
                ORDER BY ends_at ASC, id ASC
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            RETURNING id, member_id""",
        MapSqlParameterSource("now", Timestamp.from(now)).addValue("limit", limit)
    ) { row, _ ->
        ExpiredMemberSuspension(
            id = row.getLong("id"),
            memberId = row.getLong("member_id")
        )
    }
}
