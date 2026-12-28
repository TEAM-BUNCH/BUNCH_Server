package com.bunch.feed

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.feed.api.dto.FeedAdvertisementItem
import com.bunch.feed.api.dto.FeedBundleItem
import com.bunch.feed.api.dto.FeedResponse
import com.bunch.feed.application.FeedFreshBundleService
import com.bunch.feed.application.FeedService
import com.bunch.member.application.MemberWithdrawalService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Feed 6.1.1 logic 7, 6.1.4 logic 2, 6.1.5 logic 2: a bunch's just-published bundles lead its members' feed once. */
@SpringBootTest
@ActiveProfiles("test")
class FeedFreshBundleIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var feed: FeedService

    @Autowired
    private lateinit var freshBundles: FeedFreshBundleService

    @Autowired
    private lateinit var withdrawals: MemberWithdrawalService

    @Autowired
    private lateinit var transactions: PlatformTransactionManager

    private val now = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @AfterEach
    fun cleanFeedData() {
        jdbc.update("DELETE FROM feed_advertisements")
        jdbc.update("DELETE FROM bundles")
    }

    @Test
    fun `a just published bundle leads the feed once and a new feed leaves it out`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val stranger = publicBunch(member())
        val regular = published(stranger, owner, ago(Duration.ofDays(1)))
        val fresh = published(bunch, owner, ago(Duration.ofMinutes(5)))

        val first = feed.get(owner)
        assertThat(first.bundleIds()).containsExactly(fresh, regular)
        assertThat(first.bundles().map { it.justUploaded }).containsExactly(true, false)
        assertThat(first.bundleCount).isEqualTo(2)
        assertThat(feed.get(owner).bundleIds()).containsExactly(regular)
        assertThat(count("feed_fresh_bundle_views")).isEqualTo(1)
    }

    @Test
    fun `each member of the bunch is shown it on their own`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val other = member()
        join(other, issue(owner, bunch))
        bunches.updateLastUsed(other, bunch)
        val fresh = published(bunch, owner, ago(Duration.ofMinutes(5)))

        assertThat(feed.get(owner).bundleIds()).containsExactly(fresh)
        assertThat(feed.get(owner).bundleIds()).isEmpty()
        assertThat(feed.get(other).bundleIds()).containsExactly(fresh)
        assertThat(feed.get(other).bundleIds()).isEmpty()
        assertThat(count("feed_fresh_bundle_views")).isEqualTo(2)
    }

    @Test
    fun `all of them lead newest first even when the page size is smaller`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val stranger = publicBunch(member())
        val oldest = published(bunch, owner, ago(Duration.ofMinutes(30)))
        val newest = published(bunch, owner, ago(Duration.ofMinutes(10)))
        val middle = published(bunch, owner, ago(Duration.ofMinutes(20)))
        val regularNew = published(stranger, owner, ago(Duration.ofDays(1)))
        val regularOld = published(stranger, owner, ago(Duration.ofDays(2)))

        val page = feed.get(owner, 1)
        assertThat(page.bundleIds()).containsExactly(newest, middle, oldest, regularNew)
        assertThat(page.bundleCount).isEqualTo(4)
        assertThat(page.hasNext).isTrue()
        // The next page continues the list the app holds: it never leads with them again.
        assertThat(feed.get(owner, 1, page.nextCursor).bundleIds()).containsExactly(regularOld)
    }

    @Test
    fun `a bundle is shown only within seven days of its publish time`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val inside = published(bunch, owner, ago(Duration.ofDays(7).minusMinutes(1)))
        published(bunch, owner, ago(Duration.ofDays(7).plusMinutes(1)))

        assertThat(feed.get(owner).bundleIds()).containsExactly(inside)
    }

    @Test
    fun `member only drafts and bundles hidden by the operator are not shown and not recorded`() {
        val owner = member()
        val bunch = currentBunch(owner)
        published(bunch, owner, ago(Duration.ofMinutes(5)), visibility = "PRIVATE")
        published(bunch, owner, ago(Duration.ofMinutes(5)), status = "DRAFT")
        val hidden = published(bunch, owner, ago(Duration.ofMinutes(5)))
        jdbc.update("UPDATE bundles SET hidden_at = now() WHERE id = ?", hidden)

        assertThat(feed.get(owner).bundleIds()).isEmpty()
        assertThat(count("feed_fresh_bundle_views")).isZero()
    }

    @Test
    fun `a bundle of another bunch is not a new bundle of this one`() {
        val owner = member()
        currentBunch(owner)
        val stranger = publicBunch(member())
        val regular = published(stranger, owner, ago(Duration.ofMinutes(5)))

        val page = feed.get(owner)
        assertThat(page.bundleIds()).containsExactly(regular)
        assertThat(page.bundles().single().justUploaded).isFalse()
        assertThat(count("feed_fresh_bundle_views")).isZero()
    }

    @Test
    fun `switching the bunch shows that bunch's new bundle and keeps the other for later`() {
        val owner = member()
        val first = currentBunch(owner)
        val second = create(owner).id
        val inFirst = published(first, owner, ago(Duration.ofMinutes(5)))
        val inSecond = published(second, owner, ago(Duration.ofMinutes(4)))

        // Only the bunch in use leads with its own bundle.
        bunches.updateLastUsed(owner, first)
        assertThat(feed.get(owner).bundles().filter { it.justUploaded }.map { it.bundle.id }).containsExactly(inFirst)
        bunches.updateLastUsed(owner, second)
        assertThat(feed.get(owner).bundles().filter { it.justUploaded }.map { it.bundle.id }).containsExactly(inSecond)
        bunches.updateLastUsed(owner, first)
        assertThat(feed.get(owner).bundles().filter { it.justUploaded }).isEmpty()
    }

    @Test
    fun `they count as bundles for the advertisement interval and the count restarts when they leave`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val stranger = publicBunch(member())
        listOf(3L, 2L, 1L).forEach { published(stranger, owner, ago(Duration.ofDays(it))) }
        published(bunch, owner, ago(Duration.ofMinutes(5)))
        advertisement()

        // One new bundle and three more make the fourth bundle, so the advertisement comes after it.
        val first = feed.get(owner)
        assertThat(first.items.map { it.type }).containsExactly("BUNDLE", "BUNDLE", "BUNDLE", "BUNDLE", "ADVERTISEMENT")
        assertThat(first.items.last()).isInstanceOf(FeedAdvertisementItem::class.java)
        // Without it only three are left, so no advertisement.
        assertThat(feed.get(owner).items.map { it.type }).containsExactly("BUNDLE", "BUNDLE", "BUNDLE")
    }

    @Test
    fun `the following divider keeps its place after them`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val followed = publicBunch(member())
        val stranger = publicBunch(member())
        follow(bunch, followed)
        val fresh = published(bunch, owner, ago(Duration.ofMinutes(5)))
        val following = published(followed, owner, ago(Duration.ofDays(1)))
        val other = published(stranger, owner, ago(Duration.ofDays(2)))

        val page = feed.get(owner)
        assertThat(page.bundleIds()).containsExactly(fresh, following, other)
        assertThat(page.items.map { it.type })
            .containsExactly("BUNDLE", "BUNDLE", "FOLLOWING_CAUGHT_UP", "BUNDLE")
    }

    @Test
    fun `requests of one member at the same moment show a bundle only once`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val fresh = published(bunch, owner, ago(Duration.ofMinutes(5)))

        val results = concurrently(List(6) { { feed.get(owner) } })

        val shown = results.map { it.getOrThrow() }.count { page -> fresh in page.bundleIds() }
        assertThat(shown).isEqualTo(1)
        assertThat(count("feed_fresh_bundle_views")).isEqualTo(1)
    }

    @Test
    fun `the record goes away with the bundle`() {
        val owner = member()
        val bunch = currentBunch(owner)
        published(bunch, owner, ago(Duration.ofMinutes(5)))
        feed.get(owner)
        assertThat(count("feed_fresh_bundle_views")).isEqualTo(1)

        jdbc.update("DELETE FROM bundles")

        assertThat(count("feed_fresh_bundle_views")).isZero()
    }

    @Test
    fun `an older bundle never shown is found behind two hundred shown ones`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val oldest = published(bunch, owner, ago(Duration.ofMinutes(300)))
        repeat(200) { published(bunch, owner, ago(Duration.ofMinutes(it + 1L))) }
        jdbc.update(
            """INSERT INTO feed_fresh_bundle_views (member_id, bundle_id, seen_at)
            SELECT ?, id, now() FROM bundles WHERE id <> ?""",
            owner, oldest
        )

        val page = feed.get(owner)

        assertThat(page.bundleIds()).containsExactly(oldest)
        assertThat(page.bundles().single().justUploaded).isTrue()
    }

    @Test
    fun `one response carries the fifty newest and the next new feed the rest`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val newestFirst = (1L..51L).map { published(bunch, owner, ago(Duration.ofMinutes(it))) }

        assertThat(feed.get(owner).bundleIds()).containsExactlyElementsOf(newestFirst.take(50))
        assertThat(feed.get(owner).bundleIds()).containsExactly(newestFirst.last())
    }

    @Test
    fun `withdrawal removes the member's records and keeps those of others`() {
        val owner = member()
        val bunch = currentBunch(owner)
        val guest = member()
        join(guest, issue(owner, bunch))
        bunches.updateLastUsed(guest, bunch)
        published(bunch, owner, ago(Duration.ofMinutes(5)))
        feed.get(owner)
        feed.get(guest)

        withdrawals.withdraw(guest)

        assertThat(count("feed_fresh_bundle_views WHERE member_id = $guest")).isZero()
        assertThat(count("feed_fresh_bundle_views WHERE member_id = $owner")).isEqualTo(1)
    }

    @Test
    fun `a feed request running beside a withdrawal records nothing`() {
        val owner = member()
        val bunch = currentBunch(owner)
        published(bunch, owner, ago(Duration.ofMinutes(5)))
        val candidates = freshBundles.candidates(owner, bunch, now)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val claim = TransactionTemplate(transactions).execute {
                // What the withdrawal holds and changes, not committed yet.
                jdbc.queryForList("SELECT id FROM members WHERE id = ? FOR NO KEY UPDATE", owner)
                jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", owner)
                val running = executor.submit<Int> { freshBundles.claim(owner, candidates).size }
                assertThatThrownBy { running.get(500, TimeUnit.MILLISECONDS) }
                    .isInstanceOf(TimeoutException::class.java)
                running
            }!!

            assertThat(claim.get(10, TimeUnit.SECONDS)).isZero()
        } finally {
            executor.shutdownNow()
        }
        assertThat(count("feed_fresh_bundle_views")).isZero()
    }

    private fun FeedResponse.bundles() = items.filterIsInstance<FeedBundleItem>()

    private fun FeedResponse.bundleIds() = bundles().map { it.bundle.id }

    private fun ago(duration: Duration): Instant = now.minus(duration)

    private fun currentBunch(owner: Long): Long = create(owner).id.also { bunches.updateLastUsed(owner, it) }

    private fun publicBunch(owner: Long): Long = create(owner).id.also {
        jdbc.update("UPDATE bunches SET visibility='PUBLIC' WHERE id=?", it)
    }

    private fun published(
        bunch: Long,
        owner: Long,
        at: Instant,
        visibility: String = "PUBLIC",
        status: String = "PUBLISHED"
    ): Long = jdbc.queryForObject(
        """INSERT INTO bundles
            (bunch_id,created_by,status,title,visibility,published_at,created_at,updated_at)
            VALUES (?,?,?,'feed',?,?,?,?) RETURNING id""",
        Long::class.java,
        bunch, owner, status, visibility,
        if (status == "PUBLISHED") Timestamp.from(at) else null,
        Timestamp.from(at), Timestamp.from(at)
    )!!

    private fun follow(current: Long, target: Long) {
        jdbc.update(
            """INSERT INTO bunch_follows
            (follower_bunch_id,followed_bunch_id,status,created_by_member_id,created_at,approved_at)
            SELECT ?,?,'APPROVED',created_by,now(),now() FROM bunches WHERE id=?""",
            current, target, current
        )
    }

    private fun advertisement(): Long = jdbc.queryForObject(
        """INSERT INTO feed_advertisements
        (name,introduction,photo_url,place_provider,place_external_id,place_name,place_address)
        VALUES ('추천','소개','https://example.com/ad.jpg','kakao',?,'장소','주소') RETURNING id""",
        Long::class.java, UUID.randomUUID().toString()
    )!!
}
