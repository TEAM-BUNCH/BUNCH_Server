package com.bunch.feed.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface AdvertisementRepository : JpaRepository<Advertisement, Long> {
    @Query(value = """
        SELECT a.* FROM feed_advertisements a
        WHERE a.active
            AND (a.starts_at IS NULL OR a.starts_at <= :now)
            AND (a.ends_at IS NULL OR a.ends_at > :now)
            AND NOT EXISTS (
            SELECT 1 FROM feed_advertisement_hides h
            WHERE h.member_id = :memberId
                AND h.place_provider = a.place_provider
                AND h.place_external_id = a.place_external_id
        ) ORDER BY a.id
    """, nativeQuery = true)
    fun findEligible(memberId: Long, now: Instant): List<Advertisement>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Advertisement a where a.id = :id")
    fun findLocked(id: Long): Advertisement?

    // Hiding one advertisement hides its place, so another advertisement of that place is hidden too.
    // The hide keeps the place it had when it was made; an advertisement moved to another place since
    // is judged by the place it has now.
    @Query(value = """
        SELECT EXISTS (SELECT 1 FROM feed_advertisements a
            JOIN feed_advertisement_hides h ON h.place_provider = a.place_provider
                AND h.place_external_id = a.place_external_id
            WHERE h.member_id = :memberId AND a.id = :advertisementId)
    """, nativeQuery = true)
    fun isHidden(memberId: Long, advertisementId: Long): Boolean

    @Modifying
    @Query(value = """
        INSERT INTO feed_advertisement_hides (member_id, advertisement_id, bunch_id, place_provider, place_external_id)
        SELECT :memberId, a.id, :bunchId, a.place_provider, a.place_external_id
        FROM feed_advertisements a WHERE a.id = :advertisementId
        ON CONFLICT (member_id, advertisement_id, place_provider, place_external_id) DO NOTHING
    """, nativeQuery = true)
    fun hide(memberId: Long, advertisementId: Long, bunchId: Long?): Int

    @Modifying
    @Query(value = """
        INSERT INTO feed_advertisement_likes (bunch_id, advertisement_id)
        VALUES (:bunchId, :advertisementId) ON CONFLICT DO NOTHING
    """, nativeQuery = true)
    fun like(bunchId: Long, advertisementId: Long): Int

    @Modifying
    @Query(value = """
        DELETE FROM feed_advertisement_likes WHERE bunch_id = :bunchId AND advertisement_id = :advertisementId
    """, nativeQuery = true)
    fun unlike(bunchId: Long, advertisementId: Long): Int

    // Every bunch sees the same number, so nothing is left out by block or suspension (feed 6.1.5).
    @Query(value = """
        SELECT advertisement_id AS "advertisementId", count(*) AS "likeCount",
            COALESCE(bool_or(bunch_id = CAST(:currentBunchId AS BIGINT)), FALSE) AS "likedByCurrentBunch"
        FROM feed_advertisement_likes
        WHERE advertisement_id IN (:advertisementIds)
        GROUP BY advertisement_id
    """, nativeQuery = true)
    fun countLikes(currentBunchId: Long?, advertisementIds: Collection<Long>): List<AdvertisementLikeCount>

    @Query(value = """
        SELECT place_provider AS "provider", place_external_id AS "externalId"
        FROM feed_advertisement_views WHERE member_id = :memberId AND in_cycle
    """, nativeQuery = true)
    fun findSeenInCycle(memberId: Long): List<ViewedPlaceRow>

    @Query(value = """
        SELECT place_provider AS "provider", place_external_id AS "externalId"
        FROM feed_advertisement_views WHERE member_id = :memberId
        ORDER BY view_order DESC LIMIT 1
    """, nativeQuery = true)
    fun findLastViewed(memberId: Long): ViewedPlaceRow?

    @Modifying
    @Query(value = "UPDATE feed_advertisement_views SET in_cycle = FALSE WHERE member_id = :memberId",
        nativeQuery = true)
    fun startNewCycle(memberId: Long): Int

    @Modifying
    @Query(value = """
        INSERT INTO feed_advertisement_views (member_id, place_provider, place_external_id, in_cycle, view_order)
        VALUES (:memberId, :provider, :externalId, TRUE, nextval('feed_advertisement_view_order'))
        ON CONFLICT (member_id, place_provider, place_external_id)
        DO UPDATE SET in_cycle = TRUE, view_order = EXCLUDED.view_order
    """, nativeQuery = true)
    fun markViewed(memberId: Long, provider: String, externalId: String): Int

    @Modifying
    @Query(value = """
        INSERT INTO spot_counters (advertisement_id, impressions) VALUES (:advertisementId, 1)
        ON CONFLICT (advertisement_id) DO UPDATE SET impressions = spot_counters.impressions + 1
    """, nativeQuery = true)
    fun countImpression(advertisementId: Long): Int

    @Modifying
    @Query(value = """
        INSERT INTO spot_counters (advertisement_id, clicks) VALUES (:advertisementId, 1)
        ON CONFLICT (advertisement_id) DO UPDATE SET clicks = spot_counters.clicks + 1
    """, nativeQuery = true)
    fun countClick(advertisementId: Long): Int
}
