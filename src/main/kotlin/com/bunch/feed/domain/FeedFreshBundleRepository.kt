package com.bunch.feed.domain

import com.bunch.bundle.domain.Bundle
import com.bunch.social.domain.FeedAccessRepository
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import java.time.Instant

/**
 * Bundles just published by the member's current bunch that the member was not shown yet (feed 6.1.1 logic 7).
 * The record is per member: what another member of the bunch has seen does not matter.
 */
interface FeedFreshBundleRepository : Repository<Bundle, Long> {
    /**
     * Published within the window and shown outside the bunch (「전체 공개」·「일부 공개」), newest first.
     * A bundle an operator hid stays out, though the bunch's own members can still reach it elsewhere.
     * Bundles already shown to the member are left out before the page limit applies, so an older one that was
     * never shown is still found however many newer ones were.
     */
    @Query(
        "select bundle from Bundle bundle, Bunch bunch where bunch.id = bundle.bunchId " +
            "and bunch.id = :currentBunchId and " + FeedAccessRepository.PUBLISHED_ACCESS + """
            and bundle.visibility = com.bunch.bunch.domain.Visibility.PUBLIC
            and bundle.hiddenAt is null
            and bundle.publishedAt >= :since
            and not exists (select shown.bundleId from FeedFreshBundleView shown
                where shown.memberId = :memberId and shown.bundleId = bundle.id)
            order by bundle.publishedAt desc, bundle.id desc
        """
    )
    fun candidates(memberId: Long, currentBunchId: Long, since: Instant, pageable: Pageable): List<Bundle>

    /**
     * 1 when this call recorded the bundle, 0 when it was recorded before, the bundle is gone, or the member
     * has withdrawn. The share lock makes this wait for a withdrawal in progress, so none leaves a record behind.
     */
    @Modifying
    @Query(
        value = """
            INSERT INTO feed_fresh_bundle_views (member_id, bundle_id, seen_at)
            SELECT m.id, b.id, :seenAt FROM bundles b, members m
            WHERE b.id = :bundleId AND m.id = :memberId AND m.account_status = 'ACTIVE'
            FOR SHARE OF m
            ON CONFLICT (member_id, bundle_id) DO NOTHING
        """,
        nativeQuery = true
    )
    fun record(memberId: Long, bundleId: Long, seenAt: Instant): Int

    @Modifying
    @Query(value = "DELETE FROM feed_fresh_bundle_views WHERE member_id = :memberId", nativeQuery = true)
    fun deleteByMemberId(memberId: Long)
}
