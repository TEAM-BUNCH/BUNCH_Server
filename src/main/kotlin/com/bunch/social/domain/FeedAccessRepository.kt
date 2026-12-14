package com.bunch.social.domain

import com.bunch.bundle.domain.Bundle
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository

interface FeedAccessRepository : Repository<Bundle, Long> {
    @Query("select bundle from Bundle bundle, Bunch bunch where bunch.id = bundle.bunchId " +
        "and bundle.id = :bundleId and " + PUBLISHED_ACCESS)
    fun findVisibleBundle(currentBunchId: Long?, bundleId: Long): Bundle?

    @Query("select bundle from Bundle bundle, Bunch bunch where bunch.id = bundle.bunchId " +
        "and bunch.id = :bunchId and " + PUBLISHED_ACCESS + " order by bundle.publishedAt desc, bundle.id desc")
    fun findPublishedBundles(currentBunchId: Long?, bunchId: Long, pageable: Pageable): Page<Bundle>

    @Query("select bundle.id from Bundle bundle, Bunch bunch where bunch.id = bundle.bunchId " +
        "and bundle.id in :bundleIds and " + PUBLISHED_ACCESS + " and (:forFeed = false or " + FEED_EXCLUSIONS + ")")
    fun visibleBundleIds(
        currentBunchId: Long?,
        bundleIds: Collection<Long>,
        forFeed: Boolean
    ): Set<Long>

    @Query("select bunch.id from Bunch bunch where bunch.id in :bunchIds and " + VISIBLE_BUNCH)
    fun visibleBunchIds(currentBunchId: Long?, bunchIds: Collection<Long>): Set<Long>

    companion object {
        // Shared JPQL predicates for paginated feed queries. Aliases and parameters are part of feed-api.md.
        const val VISIBLE_BUNCH = """
            not exists (select block.id from BunchBlock block where
                (block.blockerBunchId = :currentBunchId and block.blockedBunchId = bunch.id) or
                (block.blockedBunchId = :currentBunchId and block.blockerBunchId = bunch.id))
            and not exists (select hide.id from FeedContentHide hide where
                hide.targetKind = com.bunch.social.domain.FeedContentKind.BUNCH and hide.targetId = bunch.id
                and hide.reporterBunchId is null)
        """

        const val PUBLISHED_VISIBILITY = VISIBLE_BUNCH + """
            and bundle.status = com.bunch.bundle.domain.BundleStatus.PUBLISHED
            and (bunch.id = :currentBunchId or (
                bundle.visibility = com.bunch.bunch.domain.Visibility.PUBLIC and (
                    bunch.visibility = com.bunch.bunch.domain.Visibility.PUBLIC or
                    exists (select follow.id from BunchFollow follow where
                        follow.followerBunchId = :currentBunchId and follow.followedBunchId = bunch.id
                        and follow.status = com.bunch.social.domain.BunchFollowStatus.APPROVED))))
        """

        const val PUBLISHED_ACCESS = PUBLISHED_VISIBILITY + """
            and ((bundle.hiddenAt is null and not exists (select suspension.id from BunchSuspension suspension where
                suspension.bunchId = bundle.bunchId and suspension.releasedAt is null
                and (suspension.endsAt is null or suspension.endsAt > current_timestamp)))
                or bunch.id = :currentBunchId)
            and not exists (select hide.id from FeedContentHide hide where
                hide.targetKind = com.bunch.social.domain.FeedContentKind.BUNDLE and hide.targetId = bundle.id
                and hide.reporterBunchId is null)
        """

        const val FEED_EXCLUSIONS = """
            (:currentBunchId is null or bunch.id <> :currentBunchId)
        """
    }
}
