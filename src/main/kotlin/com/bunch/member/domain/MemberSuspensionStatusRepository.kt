package com.bunch.member.domain

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/** The app only reads the suspensions of members; BUNCH Admin writes them. */
@Repository
class MemberSuspensionStatusRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** The suspension a member is under at [now], or null. It is not over until its end or until it is released. */
    fun findActive(
        memberId: Long,
        now: Instant
    ): MemberSuspensionNotice? = findActiveInfo(memberId, now)?.toNotice()

    /** Four-field suspension info for [memberId] at [now], or null. Admin memo is never selected. */
    fun findActiveInfo(
        memberId: Long,
        now: Instant
    ): MemberSuspensionInfo? = jdbc.query(
        """SELECT period, reason, started_at, ends_at FROM member_suspensions
            WHERE member_id = :memberId AND released_at IS NULL AND (ends_at IS NULL OR ends_at > :now)""",
        MapSqlParameterSource("memberId", memberId).addValue("now", Timestamp.from(now))
    ) { row, _ ->
        val period = row.getString("period")
        val type = when (period) {
            "PERMANENT" -> MemberSuspensionType.PERMANENT
            "DAYS_7", "DAYS_30" -> MemberSuspensionType.TEMPORARY
            else -> throw IllegalStateException("Unknown member suspension period: $period")
        }
        MemberSuspensionInfo(
            type = type,
            reason = row.getString("reason"),
            startedAt = row.getTimestamp("started_at").toInstant(),
            endsAt = row.getTimestamp("ends_at")?.toInstant()
        )
    }.singleOrNull()
}
