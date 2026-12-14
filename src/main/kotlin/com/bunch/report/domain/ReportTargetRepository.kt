package com.bunch.report.domain

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository

/**
 * Reads what the detail of a report shows: the target as it is now, and what was stored when it was reported. The
 * administrator sees it whatever the visibility and the blocks of the app are.
 */
@Repository
class ReportTargetRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    fun findBundle(bundleId: Long): BundleTargetRow? = jdbc.query(
        """SELECT b.bunch_id, b.title, b.published_at, b.hidden_at, owner.name, a.object_key,
                (SELECT count(*)::int FROM bundle_photos p WHERE p.bundle_id = b.id) AS photo_count
            FROM bundles b
            JOIN bunches owner ON owner.id = b.bunch_id
            LEFT JOIN image_assets a ON a.id = owner.profile_image_asset_id
            WHERE b.id = :id""",
        MapSqlParameterSource("id", bundleId)
    ) { row, _ ->
        BundleTargetRow(
            bunchId = row.getLong("bunch_id"),
            title = row.getString("title"),
            publishedAt = row.getTimestamp("published_at")?.toInstant(),
            bunchName = row.getString("name"),
            bunchImageKey = row.getString("object_key"),
            photoCount = row.getInt("photo_count"),
            hidden = row.getTimestamp("hidden_at") != null
        )
    }.singleOrNull()

    /** The nicknames of the members of a bundle; a member with none is left in as null. */
    fun findParticipantNicknames(bundleId: Long): List<String?> = jdbc.query(
        """SELECT m.nickname FROM bundle_participants p JOIN members m ON m.id = p.member_id
            WHERE p.bundle_id = :id ORDER BY p.joined_at, p.id""",
        MapSqlParameterSource("id", bundleId)
    ) { row, _ -> row.getString("nickname") }

    /** The keys of the first photos of a bundle in its order. */
    fun findPhotoKeys(
        bundleId: Long,
        limit: Int
    ): List<String> = jdbc.query(
        """SELECT a.object_key FROM bundle_photos p JOIN image_assets a ON a.id = p.image_asset_id
            WHERE p.bundle_id = :id ORDER BY p.position, p.id LIMIT :limit""",
        MapSqlParameterSource("id", bundleId).addValue("limit", limit)
    ) { row, _ -> row.getString("object_key") }

    fun findComment(commentId: Long): CommentRow? = jdbc.query(
        """SELECT c.id, c.bundle_id, c.parent_id, c.author_member_id, m.nickname, a.object_key, m.account_status,
                coalesce(writer.name, c.badge_name) AS bunch_name, c.content, c.created_at, c.deleted_at, c.hidden_at
            FROM social_comments c
            JOIN members m ON m.id = c.author_member_id
            LEFT JOIN image_assets a ON a.id = m.profile_image_asset_id
            LEFT JOIN bunches writer ON writer.id = c.acting_bunch_id
            WHERE c.id = :id""",
        MapSqlParameterSource("id", commentId)
    ) { row, _ ->
        CommentRow(
            id = row.getLong("id"),
            bundleId = row.getLong("bundle_id"),
            parentId = row.getLong("parent_id").takeUnless { row.wasNull() },
            authorMemberId = row.getLong("author_member_id"),
            authorNickname = row.getString("nickname"),
            authorImageKey = row.getString("object_key"),
            authorWithdrawn = row.getString("account_status") == "WITHDRAWN",
            bunchName = row.getString("bunch_name"),
            content = row.getString("content"),
            createdAt = row.getTimestamp("created_at").toInstant(),
            deleted = row.getTimestamp("deleted_at") != null,
            hidden = row.getTimestamp("hidden_at") != null
        )
    }.singleOrNull()

    fun findWriter(memberId: Long): WriterRow? = jdbc.query(
        """SELECT a.object_key, m.account_status FROM members m
            LEFT JOIN image_assets a ON a.id = m.profile_image_asset_id WHERE m.id = :id""",
        MapSqlParameterSource("id", memberId)
    ) { row, _ ->
        WriterRow(row.getString("object_key"), row.getString("account_status") == "WITHDRAWN")
    }.singleOrNull()

    fun findBundleLine(bundleId: Long): BundleLineRow? = jdbc.query(
        """SELECT b.title, b.published_at, owner.name FROM bundles b
            JOIN bunches owner ON owner.id = b.bunch_id WHERE b.id = :id""",
        MapSqlParameterSource("id", bundleId)
    ) { row, _ ->
        BundleLineRow(
            title = row.getString("title"),
            publishedAt = row.getTimestamp("published_at")?.toInstant(),
            bunchName = row.getString("name")
        )
    }.singleOrNull()

    /** The replies of a thread that are not deleted and are not the reported one (admin specification 9.3.8). */
    fun countOtherReplies(
        rootId: Long,
        reportedId: Long
    ): Int = jdbc.queryForObject(
        """SELECT count(*) FROM social_comments
            WHERE parent_id = :rootId AND id <> :reportedId AND deleted_at IS NULL""",
        MapSqlParameterSource("rootId", rootId).addValue("reportedId", reportedId),
        Int::class.java
    )!!

    fun findBunch(bunchId: Long): BunchTargetRow? = jdbc.query(
        """SELECT target.name, a.object_key, target.visibility, target.introduction, target.created_at,
                ${BunchCountSql.MEMBERS} AS member_count,
                ${BunchCountSql.PUBLISHED_BUNDLES} AS bundle_count,
                ${BunchCountSql.FOLLOWERS} AS follower_count,
                ${BunchCountSql.BLOCKED_BY} AS blocked_by_count,
                (SELECT m.nickname FROM bunch_memberships ms JOIN members m ON m.id = ms.member_id
                    WHERE ms.bunch_id = target.id AND ms.status = 'ACTIVE' AND ms.role = 'OWNER'
                    LIMIT 1) AS admin_nickname
            FROM bunches target
            LEFT JOIN image_assets a ON a.id = target.profile_image_asset_id
            WHERE target.id = :id""",
        MapSqlParameterSource("id", bunchId)
    ) { row, _ ->
        BunchTargetRow(
            name = row.getString("name"),
            imageKey = row.getString("object_key"),
            visibility = row.getString("visibility"),
            introduction = row.getString("introduction"),
            createdAt = row.getTimestamp("created_at").toInstant(),
            memberCount = row.getInt("member_count"),
            bundleCount = row.getInt("bundle_count"),
            followerCount = row.getInt("follower_count"),
            blockedByCount = row.getInt("blocked_by_count"),
            mainAdminNickname = row.getString("admin_nickname")
        )
    }.singleOrNull()

    fun findSnapshot(reportNo: Long): StoredSnapshot? {
        val parameters = MapSqlParameterSource("id", reportNo)
        val members = jdbc.query(
            "SELECT role, member_id, nickname FROM report_snapshot_members WHERE snapshot_id = :id " +
                "ORDER BY role, member_id",
            parameters
        ) { row, _ -> SnapshotMember(row.getString("role"), row.getLong("member_id"), row.getString("nickname")) }

        return jdbc.query(
            "SELECT target_bunch_id, target_bunch_name, content::text AS content FROM report_snapshots WHERE id = :id",
            parameters
        ) { row, _ ->
            StoredSnapshot(
                row.getLong("target_bunch_id").takeUnless { row.wasNull() },
                row.getString("target_bunch_name"),
                row.getString("content"),
                members
            )
        }.singleOrNull()
    }
}
