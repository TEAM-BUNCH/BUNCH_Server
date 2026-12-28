package com.bunch.feed.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import org.hibernate.annotations.Immutable
import java.time.Instant

/**
 * A just-published bundle already shown to a member, as the candidate query reads it (feed 6.1.1 logic 7).
 * Rows are written and removed by [FeedFreshBundleRepository].
 */
@Entity
@Immutable
@Table(name = "feed_fresh_bundle_views")
@IdClass(FeedFreshBundleViewId::class)
class FeedFreshBundleView(
    @Id
    @Column(name = "member_id")
    val memberId: Long,

    @Id
    @Column(name = "bundle_id")
    val bundleId: Long,

    @Column(name = "seen_at", nullable = false)
    val seenAt: Instant
)
