package com.bunch.report.domain

import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.MembershipRole
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet

/** What the detail of a suspended or released member or bunch shows (admin specification 9.2.4, 9.2.8, 9.2.11). */
@Repository
class SuspensionRecordRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** The suspensions of a member, the latest first. */
    fun findOfMember(memberId: Long): List<StoredSuspension> = jdbc.query(
        """SELECT period, started_at, ends_at, reason, released_at, NULL::int AS counted_bundles
            FROM member_suspensions WHERE member_id = :id ORDER BY started_at DESC, id DESC""",
        id(memberId)
    ) { row, _ -> suspension(row) }

    fun findOfBunch(bunchId: Long): List<StoredSuspension> = jdbc.query(
        """SELECT period, started_at, ends_at, reason, released_at, counted_bundles
            FROM bunch_suspensions WHERE bunch_id = :id ORDER BY started_at DESC, id DESC""",
        id(bunchId)
    ) { row, _ -> suspension(row) }

    fun findMember(memberId: Long): MemberProfileRow? = jdbc.query(
        """SELECT m.nickname, m.account_status, a.object_key,
                (SELECT e.provider FROM external_identity e WHERE e.member_id = m.id ORDER BY e.id LIMIT 1) AS provider
            FROM members m LEFT JOIN image_assets a ON a.id = m.profile_image_asset_id WHERE m.id = :id""",
        id(memberId)
    ) { row, _ ->
        MemberProfileRow(
            nickname = row.getString("nickname"),
            withdrawn = row.getString("account_status") == "WITHDRAWN",
            imageKey = row.getString("object_key"),
            provider = row.getString("provider")
        )
    }.singleOrNull()

    fun findBunchesOfMember(memberId: Long): List<MemberBunchRow> = jdbc.query(
        """SELECT b.id, b.name, s.role FROM bunch_memberships s JOIN bunches b ON b.id = s.bunch_id
            WHERE s.member_id = :id AND s.status = 'ACTIVE' ORDER BY s.joined_at, s.id""",
        id(memberId)
    ) { row, _ ->
        MemberBunchRow(row.getLong("id"), row.getString("name"), MembershipRole.valueOf(row.getString("role")))
    }

    /** A bunch as it is now; of a deleted one only the name and the main administrator of its latest report. */
    fun findBunch(bunchId: Long): BunchProfileRow = jdbc.query(
        """SELECT b.name, a.object_key, b.created_at,
                (SELECT m.nickname FROM bunch_memberships s JOIN members m ON m.id = s.member_id
                    WHERE s.bunch_id = b.id AND s.status = 'ACTIVE' AND s.role = 'OWNER'
                    ORDER BY s.role_granted_at, s.id LIMIT 1) AS admin_nickname,
                (SELECT count(*)::int FROM bunch_memberships s
                    WHERE s.bunch_id = b.id AND s.status = 'ACTIVE') AS member_count
            FROM bunches b LEFT JOIN image_assets a ON a.id = b.profile_image_asset_id WHERE b.id = :id""",
        id(bunchId)
    ) { row, _ ->
        BunchProfileRow(
            name = row.getString("name"),
            imageKey = row.getString("object_key"),
            createdAt = row.getTimestamp("created_at").toInstant(),
            deleted = false,
            adminNickname = row.getString("admin_nickname"),
            memberCount = row.getInt("member_count")
        )
    }.singleOrNull() ?: BunchProfileRow(storedName(bunchId), null, null, true, null, 0)

    private fun storedName(bunchId: Long): String? = jdbc.query(
        """SELECT target_bunch_name FROM report_snapshots
            WHERE target_bunch_id = :id AND target_bunch_name IS NOT NULL ORDER BY captured_at DESC, id DESC LIMIT 1""",
        id(bunchId)
    ) { row, _ -> row.getString("target_bunch_name") }.singleOrNull()

    private fun id(value: Long) = MapSqlParameterSource("id", value)

    private fun suspension(row: ResultSet) = StoredSuspension(
        period = SuspensionPeriod.valueOf(row.getString("period")),
        startedAt = row.getTimestamp("started_at").toInstant(),
        endsAt = row.getTimestamp("ends_at")?.toInstant(),
        reason = row.getString("reason")?.let(BunchReportReason::valueOf),
        releasedAt = row.getTimestamp("released_at")?.toInstant(),
        countedBundles = row.getInt("counted_bundles").takeUnless { row.wasNull() }
    )
}
