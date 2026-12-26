package com.bunch.report.domain

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/**
 * Removes the report records that are past their retention. The stored snapshot of a report and its members go with
 * the report (V60).
 *
 * The reports of a bundle or a comment that is still hidden are kept: its detail, which is opened by a report, is the
 * only way to show it again. Once it is shown again, or removed while it was hidden, they are kept a year from then.
 */
@Repository
class ReportRetentionRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** Reports of bundles and comments that were handled before the given time. */
    fun deleteContentReportsHandledBefore(cutoff: Instant): Int = jdbc.update(CONTENT_REPORTS, parameters(cutoff))

    /**
     * Notes when the target of a handled report was found to be removed: a deleted comment from the time it was
     * deleted, a bundle that is gone from now. Returns how many were noted. Only a target removed while it was hidden
     * moves the end of the retention (see [CONTENT_REPORTS]).
     */
    fun markRemovedTargets(now: Instant): Int = jdbc.update(
        """UPDATE social_content_reports r
            SET target_removed_at = CASE r.target_kind
                WHEN 'COMMENT' THEN coalesce(
                    (SELECT c.deleted_at FROM social_comments c WHERE c.id = r.target_id), :now)
                ELSE :now
            END
            WHERE r.target_removed_at IS NULL AND r.status IN ('ACTIONED', 'DISMISSED') AND (
                (r.target_kind = 'BUNDLE' AND NOT EXISTS (SELECT 1 FROM bundles b WHERE b.id = r.target_id))
                OR (r.target_kind = 'COMMENT' AND NOT EXISTS (
                    SELECT 1 FROM social_comments c WHERE c.id = r.target_id AND c.deleted_at IS NULL)))""",
        MapSqlParameterSource("now", Timestamp.from(now))
    )

    /** Reports of bunches that were handled before the given time. */
    fun deleteProfileReportsHandledBefore(cutoff: Instant): Int = jdbc.update(PROFILE_REPORTS, parameters(cutoff))

    /** The history, made before the given time, of targets that have no report left. */
    fun deleteActionsWithoutReportsBefore(cutoff: Instant): Int = jdbc.update(ACTIONS, parameters(cutoff))

    /** The suspensions of bunches whose last suspension ended before the given time. */
    fun deleteBunchSuspensionsEndedBefore(cutoff: Instant): Int =
        jdbc.update(suspensionsOf("bunch_suspensions", "bunch_id", "NULL::timestamptz"), parameters(cutoff))

    /**
     * The suspensions of members whose last suspension ended before the given time. A suspension for good of a member
     * who withdrew ends when the withdrawal was seen.
     */
    fun deleteMemberSuspensionsEndedBefore(cutoff: Instant): Int =
        jdbc.update(suspensionsOf("member_suspensions", "member_id", "o.withdrawn_seen_at"), parameters(cutoff))

    /** Notes the day a member who is suspended for good was found to have withdrawn. Returns how many were noted. */
    fun markWithdrawnMembers(now: Instant): Int = jdbc.update(
        """UPDATE member_suspensions s SET withdrawn_seen_at = :now
            WHERE s.released_at IS NULL AND s.ends_at IS NULL AND s.withdrawn_seen_at IS NULL
                AND EXISTS (SELECT 1 FROM members m WHERE m.id = s.member_id AND m.account_status = 'WITHDRAWN')""",
        MapSqlParameterSource("now", Timestamp.from(now))
    )

    private fun parameters(cutoff: Instant) = MapSqlParameterSource("cutoff", Timestamp.from(cutoff))

    private companion object {
        // A suspension ends when it is released, or when its time is up. One that has no end yet is not over, and a
        // bunch or member whose last suspension ended a year ago loses all of them (the history is kept for a year
        // after the last release).
        fun suspensionsOf(
            table: String,
            owner: String,
            endOfOneForGood: String
        ) = """
            DELETE FROM $table s
            WHERE NOT EXISTS (
                SELECT 1 FROM $table o
                WHERE o.$owner = s.$owner AND (
                    CASE
                        WHEN o.released_at IS NOT NULL THEN least(o.released_at, coalesce(o.ends_at, o.released_at))
                        WHEN o.ends_at IS NOT NULL THEN o.ends_at
                        ELSE $endOfOneForGood
                    END IS NULL
                    OR CASE
                        WHEN o.released_at IS NOT NULL THEN least(o.released_at, coalesce(o.ends_at, o.released_at))
                        WHEN o.ends_at IS NOT NULL THEN o.ends_at
                        ELSE $endOfOneForGood
                    END >= :cutoff
                )
            )"""

        // A report is kept a year from the time it was handled. If its target was hidden after that, the year starts
        // when the target was shown again, or, when it was removed while hidden, when it was removed (the removal
        // by an administrator, or by its writer, which is noted on the report). One that was never hidden is not
        // changed by what happens to its target. Suspending the writer of a reported comment hides it too; the
        // writer's other comments are only closed with it (SUSPEND_BULK), not hidden, so they do not count.
        const val HOLD_ENDED_AT = """(
                SELECT CASE latest.action
                    WHEN 'UNHIDE' THEN latest.created_at
                    ELSE greatest(r.target_removed_at, (
                        SELECT max(d.created_at) FROM moderation_actions d
                        WHERE d.target_kind = r.target_kind AND d.target_id = r.target_id
                            AND d.action IN ('DELETE', 'AUTHOR_DELETED', 'AUTHOR_WITHDRAWN')
                            AND d.created_at > latest.created_at))
                END
                FROM (SELECT a.action, a.created_at FROM moderation_actions a
                    WHERE a.target_kind = r.target_kind AND a.target_id = r.target_id
                        AND (a.action IN ('HIDE', 'UNHIDE')
                            OR (a.target_kind = 'COMMENT' AND a.action = 'SUSPEND'))
                    ORDER BY a.created_at DESC, a.id DESC LIMIT 1) latest)"""

        // The first test on reviewed_at only skips the look-up in HOLD_ENDED_AT for reports handled within the year;
        // the greatest of the two is never earlier than it, so it removes nothing the second test would keep.
        const val CONTENT_REPORTS = """
            DELETE FROM social_content_reports r
            WHERE r.status IN ('ACTIONED', 'DISMISSED')
                AND r.reviewed_at < :cutoff
                AND greatest(r.reviewed_at, $HOLD_ENDED_AT) < :cutoff
                -- A target gone since markRemovedTargets ran is not noted yet; its report waits for the next run.
                AND NOT (r.target_removed_at IS NULL AND (
                    (r.target_kind = 'BUNDLE' AND NOT EXISTS (SELECT 1 FROM bundles b WHERE b.id = r.target_id))
                    OR (r.target_kind = 'COMMENT' AND NOT EXISTS (
                        SELECT 1 FROM social_comments c WHERE c.id = r.target_id AND c.deleted_at IS NULL))))
                AND NOT EXISTS (SELECT 1 FROM bundles b
                    WHERE r.target_kind = 'BUNDLE' AND b.id = r.target_id AND b.hidden_at IS NOT NULL)
                AND NOT EXISTS (SELECT 1 FROM social_comments c
                    WHERE r.target_kind = 'COMMENT' AND c.id = r.target_id
                        AND c.hidden_at IS NOT NULL AND c.deleted_at IS NULL)"""

        const val PROFILE_REPORTS = """
            DELETE FROM bunch_profile_reports
            WHERE status IN ('ACTIONED', 'DISMISSED') AND reviewed_at < :cutoff"""

        const val ACTIONS = """
            DELETE FROM moderation_actions a
            WHERE a.created_at < :cutoff
                AND NOT EXISTS (SELECT 1 FROM social_content_reports r
                    WHERE r.target_kind = a.target_kind AND r.target_id = a.target_id)
                AND NOT EXISTS (SELECT 1 FROM bunch_profile_reports r
                    WHERE a.target_kind = 'BUNCH' AND r.target_bunch_id = a.target_id)"""
    }
}
