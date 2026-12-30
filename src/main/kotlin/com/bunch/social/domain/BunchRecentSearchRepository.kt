package com.bunch.social.domain

import com.bunch.bunch.domain.Bunch
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import java.time.Instant

interface BunchRecentSearchRepository : Repository<Bunch, Long> {
    // Opening a bunch again only moves it to the top.
    @Modifying
    @Query(value = """
        INSERT INTO bunch_recent_searches (member_id, bunch_id, target_bunch_id, searched_at)
        VALUES (:memberId, :bunchId, :targetBunchId, :searchedAt)
        ON CONFLICT (member_id, bunch_id, target_bunch_id) DO UPDATE SET searched_at = EXCLUDED.searched_at
    """, nativeQuery = true)
    fun save(memberId: Long, bunchId: Long, targetBunchId: Long, searchedAt: Instant): Int

    // The oldest ones go when there are more than the limit.
    @Modifying
    @Query(value = """
        DELETE FROM bunch_recent_searches
        WHERE member_id = :memberId AND bunch_id = :bunchId AND target_bunch_id NOT IN (
            SELECT target_bunch_id FROM bunch_recent_searches
            WHERE member_id = :memberId AND bunch_id = :bunchId
            ORDER BY searched_at DESC, target_bunch_id DESC LIMIT :limit
        )
    """, nativeQuery = true)
    fun trim(memberId: Long, bunchId: Long, limit: Int): Int

    @Query(value = """
        SELECT target_bunch_id FROM bunch_recent_searches
        WHERE member_id = :memberId AND bunch_id = :bunchId
        ORDER BY searched_at DESC, target_bunch_id DESC
    """, nativeQuery = true)
    fun findTargetIds(memberId: Long, bunchId: Long): List<Long>

    @Modifying
    @Query(value = """
        DELETE FROM bunch_recent_searches
        WHERE member_id = :memberId AND bunch_id = :bunchId AND target_bunch_id = :targetBunchId
    """, nativeQuery = true)
    fun delete(memberId: Long, bunchId: Long, targetBunchId: Long): Int

    @Modifying
    @Query(value = "DELETE FROM bunch_recent_searches WHERE member_id = :memberId AND bunch_id = :bunchId",
        nativeQuery = true)
    fun deleteAll(memberId: Long, bunchId: Long): Int

    // Every bunch of the member, for a withdrawal.
    @Modifying
    @Query(value = "DELETE FROM bunch_recent_searches WHERE member_id = :memberId", nativeQuery = true)
    fun deleteAllOfMember(memberId: Long): Int

    @Query("""select suspension.bunchId from BunchSuspension suspension
        where suspension.bunchId in :bunchIds and suspension.releasedAt is null
        and (suspension.endsAt is null or suspension.endsAt > :now)""")
    fun findSuspendedBunchIds(bunchIds: Collection<Long>, now: Instant): Set<Long>
}
