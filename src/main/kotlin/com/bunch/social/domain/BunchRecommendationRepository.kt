package com.bunch.social.domain

import com.bunch.bunch.domain.Bunch
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import java.time.Instant

interface BunchRecommendationRepository : Repository<Bunch, Long> {
    // Candidates the current bunch knows: followed by a bunch it follows, or sharing a member.
    @Query(value = "SELECT c.id FROM bunches c WHERE " + CANDIDATE + """
        AND (EXISTS (SELECT 1 FROM bunch_follows mine
                JOIN bunch_follows theirs ON theirs.follower_bunch_id = mine.followed_bunch_id
                WHERE mine.follower_bunch_id = :currentBunchId AND mine.status = 'APPROVED'
                    AND theirs.followed_bunch_id = c.id AND theirs.status = 'APPROVED')
            OR EXISTS (SELECT 1 FROM bunch_memberships mine
                JOIN bunch_memberships theirs ON theirs.member_id = mine.member_id
                JOIN members member ON member.id = mine.member_id
                WHERE mine.bunch_id = :currentBunchId AND mine.status = 'ACTIVE'
                    AND theirs.bunch_id = c.id AND theirs.status = 'ACTIVE'
                    AND member.account_status = 'ACTIVE'))
        ORDER BY c.id
    """, nativeQuery = true)
    fun findKnown(currentBunchId: Long): List<Long>

    // Candidates that published a public bundle since the given time.
    @Query(value = "SELECT c.id FROM bunches c WHERE " + CANDIDATE + """
        AND EXISTS (SELECT 1 FROM bundles b WHERE b.bunch_id = c.id AND """ + PUBLIC_BUNDLE + """
            AND b.published_at >= :since)
        ORDER BY c.id
    """, nativeQuery = true)
    fun findRecentlyPublished(currentBunchId: Long, since: Instant): List<Long>

    @Query(value = """
        SELECT theirs.followed_bunch_id AS "candidateId", middle.name AS "middleBunchName"
        FROM bunch_follows mine
        JOIN bunch_follows theirs ON theirs.follower_bunch_id = mine.followed_bunch_id AND theirs.status = 'APPROVED'
        JOIN bunches middle ON middle.id = mine.followed_bunch_id
        WHERE mine.follower_bunch_id = :currentBunchId AND mine.status = 'APPROVED'
            AND theirs.followed_bunch_id IN (:candidateIds)
        ORDER BY theirs.followed_bunch_id, middle.id
    """, nativeQuery = true)
    fun findFollowedBy(currentBunchId: Long, candidateIds: Collection<Long>): List<FollowedByLink>

    // Ordered as the member list of the candidate: main manager, co-manager, member, then by nickname (feed 5.6.1).
    @Query(value = """
        SELECT theirs.bunch_id AS "candidateId", member.nickname AS "nickname"
        FROM bunch_memberships mine
        JOIN bunch_memberships theirs ON theirs.member_id = mine.member_id AND theirs.status = 'ACTIVE'
        JOIN members member ON member.id = mine.member_id AND member.account_status = 'ACTIVE'
        WHERE mine.bunch_id = :currentBunchId AND mine.status = 'ACTIVE'
            AND theirs.bunch_id IN (:candidateIds) AND member.nickname IS NOT NULL
        ORDER BY theirs.bunch_id,
            CASE theirs.role WHEN 'OWNER' THEN 0 WHEN 'CO_OWNER' THEN 1 ELSE 2 END,
            member.nickname
    """, nativeQuery = true)
    fun findMemberRelations(currentBunchId: Long, candidateIds: Collection<Long>): List<MemberRelationLink>

    companion object {
        // A published bundle open to everyone, not taken down by the operator (feed 5.10.1 logic 1, 6.1.1 logic 4).
        private const val PUBLIC_BUNDLE = """
            b.status = 'PUBLISHED' AND b.visibility = 'PUBLIC' AND b.hidden_at IS NULL
            AND NOT EXISTS (SELECT 1 FROM feed_content_hides bundle_hide
                WHERE bundle_hide.target_kind = 'BUNDLE' AND bundle_hide.target_id = b.id
                    AND bundle_hide.reporter_bunch_id IS NULL)
        """

        // Feed 6.4.3 logic 2. Waiting for approval is not following, so a requested bunch is not a candidate.
        private const val CANDIDATE = """
            c.visibility = 'PUBLIC' AND c.id <> :currentBunchId
            AND NOT EXISTS (SELECT 1 FROM bunch_follows follow
                WHERE follow.follower_bunch_id = :currentBunchId AND follow.followed_bunch_id = c.id)
            AND NOT EXISTS (SELECT 1 FROM bunch_blocks block WHERE
                (block.blocker_bunch_id = :currentBunchId AND block.blocked_bunch_id = c.id)
                OR (block.blocked_bunch_id = :currentBunchId AND block.blocker_bunch_id = c.id))
            AND NOT EXISTS (SELECT 1 FROM feed_content_hides bunch_hide
                WHERE bunch_hide.target_kind = 'BUNCH' AND bunch_hide.target_id = c.id
                    AND bunch_hide.reporter_bunch_id IS NULL)
            AND NOT EXISTS (SELECT 1 FROM bunch_suspensions suspension
                WHERE suspension.bunch_id = c.id AND suspension.released_at IS NULL
                    AND (suspension.ends_at IS NULL OR suspension.ends_at > now()))
            AND EXISTS (SELECT 1 FROM bundles b WHERE b.bunch_id = c.id AND """ + PUBLIC_BUNDLE + """)
        """
    }
}
