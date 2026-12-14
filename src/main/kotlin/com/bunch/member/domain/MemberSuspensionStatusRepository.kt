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
    ): MemberSuspensionNotice? = jdbc.query(
        """SELECT reason, ends_at FROM member_suspensions
            WHERE member_id = :memberId AND released_at IS NULL AND (ends_at IS NULL OR ends_at > :now)""",
        MapSqlParameterSource("memberId", memberId).addValue("now", Timestamp.from(now))
    ) { row, _ ->
        MemberSuspensionNotice(row.getString("reason"), row.getTimestamp("ends_at")?.toInstant())
    }.singleOrNull()
}
