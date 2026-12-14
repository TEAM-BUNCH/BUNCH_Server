package com.bunch.report.domain

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/**
 * What was handled of a bunch or a writer, which the detail of a report counts (admin specification 9.3.14). A content
 * counts once, when the last of what an administrator did to it hid or deleted it: one that was shown again does not
 * count, and one that was only closed with a suspension or by its writer was not hidden or deleted by a report.
 */
@Repository
class AccumulationRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** The bundles of a bunch that were hidden or deleted at or after [since], the latest first. */
    fun findBundlesOfBunch(
        bunchId: Long,
        since: Instant
    ): List<CountedContentRow> = jdbc.query(
        """WITH bundle_bunch AS (
                SELECT DISTINCT ON (r.target_id) r.target_id AS bundle_id, s.target_bunch_id AS bunch_id
                FROM social_content_reports r JOIN report_snapshots s ON s.content_report_id = r.id
                WHERE r.target_kind = 'BUNDLE'
                ORDER BY r.target_id, r.created_at DESC, r.id DESC
            ), last_action AS (
                SELECT DISTINCT ON (a.target_id) a.target_id, a.action, a.memo, a.created_at
                FROM moderation_actions a JOIN bundle_bunch bb ON bb.bundle_id = a.target_id
                WHERE a.target_kind = 'BUNDLE' AND bb.bunch_id = :ownerId AND a.action IN ('HIDE', 'UNHIDE', 'DELETE')
                ORDER BY a.target_id, a.created_at DESC, a.id DESC
            )
            SELECT target_id, action, memo, created_at FROM last_action
            WHERE action IN ('HIDE', 'DELETE') AND created_at >= :since
            ORDER BY created_at DESC, target_id DESC""",
        parameters(bunchId, since)
    ) { row, _ -> counted(row) }

    /** The comments and replies a member wrote, in any bunch, that were hidden or deleted at or after [since]. */
    fun findCommentsOfMember(
        memberId: Long,
        since: Instant
    ): List<CountedContentRow> = jdbc.query(
        """WITH last_action AS (
                SELECT DISTINCT ON (a.target_id) a.target_id, a.action, a.memo, a.created_at
                FROM moderation_actions a
                WHERE a.target_kind = 'COMMENT' AND a.target_member_id = :ownerId
                    AND a.action IN ('HIDE', 'UNHIDE', 'DELETE')
                ORDER BY a.target_id, a.created_at DESC, a.id DESC
            )
            SELECT target_id, action, memo, created_at FROM last_action
            WHERE action IN ('HIDE', 'DELETE') AND created_at >= :since
            ORDER BY created_at DESC, target_id DESC""",
        parameters(memberId, since)
    ) { row, _ -> counted(row) }

    /** When the last suspension of a bunch ended (released, or its time up) at or before [now], or null. */
    fun findLastBunchSuspensionEnd(
        bunchId: Long,
        now: Instant
    ): Instant? = lastEnd("bunch_suspensions", "bunch_id", bunchId, now)

    fun findLastMemberSuspensionEnd(
        memberId: Long,
        now: Instant
    ): Instant? = lastEnd("member_suspensions", "member_id", memberId, now)

    /** How many times a bunch was suspended: those that were released stay, those that were purged do not (9.3.21). */
    fun countBunchSuspensions(bunchId: Long): Int = count("bunch_suspensions", "bunch_id", bunchId)

    fun countMemberSuspensions(memberId: Long): Int = count("member_suspensions", "member_id", memberId)

    /** The title of a reported bundle: what it is now, and what was stored when it is gone. */
    fun findBundleTitle(bundleId: Long): String? = jdbc.query(
        """SELECT coalesce(b.title, s.content ->> 'title') AS title
            FROM social_content_reports r
            JOIN report_snapshots s ON s.content_report_id = r.id
            LEFT JOIN bundles b ON b.id = r.target_id
            WHERE r.target_kind = 'BUNDLE' AND r.target_id = :id
            ORDER BY r.created_at DESC, r.id DESC LIMIT 1""",
        MapSqlParameterSource("id", bundleId)
    ) { row, _ -> row.getString("title") }.singleOrNull()

    /** What a reported comment said when it was reported, and whether it is a reply. */
    fun findCommentLine(commentId: Long): CommentLine? = jdbc.query(
        """SELECT (s.content ->> 'reply')::boolean AS reply, s.content ->> 'text' AS text
            FROM social_content_reports r JOIN report_snapshots s ON s.content_report_id = r.id
            WHERE r.target_kind = 'COMMENT' AND r.target_id = :id
            ORDER BY r.created_at DESC, r.id DESC LIMIT 1""",
        MapSqlParameterSource("id", commentId)
    ) { row, _ -> CommentLine(row.getBoolean("reply"), row.getString("text")) }.singleOrNull()

    private fun lastEnd(
        table: String,
        owner: String,
        ownerId: Long,
        now: Instant
    ): Instant? = jdbc.queryForObject(
        """SELECT max(ended) FROM (
                SELECT CASE
                    WHEN released_at IS NOT NULL THEN least(released_at, coalesce(ends_at, released_at))
                    ELSE ends_at
                END AS ended
                FROM $table WHERE $owner = :ownerId
            ) suspensions WHERE ended <= :now""",
        MapSqlParameterSource("ownerId", ownerId).addValue("now", Timestamp.from(now)),
        Timestamp::class.java
    )?.toInstant()

    private fun count(
        table: String,
        owner: String,
        ownerId: Long
    ): Int = jdbc.queryForObject(
        "SELECT count(*) FROM $table WHERE $owner = :ownerId",
        MapSqlParameterSource("ownerId", ownerId),
        Int::class.java
    )!!

    private fun parameters(
        ownerId: Long,
        since: Instant
    ) = MapSqlParameterSource("ownerId", ownerId).addValue("since", Timestamp.from(since))

    private fun counted(row: java.sql.ResultSet) = CountedContentRow(
        targetId = row.getLong("target_id"),
        action = ModerationActionType.valueOf(row.getString("action")),
        memo = row.getString("memo"),
        processedAt = row.getTimestamp("created_at").toInstant()
    )

    /** What a comment or reply said, as it was stored. */
    data class CommentLine(
        val reply: Boolean,
        val text: String?
    )
}
