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
     * Which of them were shown before is told by [seen].
     */
    @Query(
        "select bundle from Bundle bundle, Bunch bunch where bunch.id = bundle.bunchId " +
            "and bunch.id = :currentBunchId and " + FeedAccessRepository.PUBLISHED_ACCESS + """
            and bundle.visibility = com.bunch.bunch.domain.Visibility.PUBLIC
            and bundle.hiddenAt is null
            and bundle.publishedAt >= :since
            order by bundle.publishedAt desc, bundle.id desc
        """
    )
    fun candidates(currentBunchId: Long, since: Instant, pageable: Pageable): List<Bundle>

    @Query(
        value = "SELECT bundle_id FROM feed_fresh_bundle_views " +
            "WHERE member_id = :memberId AND bundle_id IN (:bundleIds)",
        nativeQuery = true
    )
    fun seen(memberId: Long, bundleIds: Collection<Long>): List<Long>

    /** 1 when this call recorded the bundle, 0 when it was recorded before (or the bundle is gone). */
    @Modifying
    @Query(
        value = """
            INSERT INTO feed_fresh_bundle_views (member_id, bundle_id, seen_at)
            SELECT :memberId, b.id, :seenAt FROM bundles b WHERE b.id = :bundleId
            ON CONFLICT (member_id, bundle_id) DO NOTHING
        """,
        nativeQuery = true
    )
    fun record(memberId: Long, bundleId: Long, seenAt: Instant): Int
}
