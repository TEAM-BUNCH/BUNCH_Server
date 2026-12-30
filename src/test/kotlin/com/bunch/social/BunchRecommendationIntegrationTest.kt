package com.bunch.social

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.bunch.domain.BunchRepository
import com.bunch.social.api.dto.RecommendationReasonType
import com.bunch.social.application.BunchRecommendationService
import com.bunch.social.domain.BunchFollowRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.Mockito.doAnswer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@SpringBootTest
@ActiveProfiles("test")
class BunchRecommendationIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var recommendations: BunchRecommendationService

    // A repository interface cannot call its real method as a spy, so the card read is answered from this one.
    @MockitoSpyBean
    private lateinit var cards: BunchFollowRepository

    @Autowired
    private lateinit var bunchRepository: BunchRepository

    // A suspension record stays when its bunch is deleted, so the shared cleanup does not remove it.
    @AfterEach
    fun removeSuspensions() {
        jdbc.update("DELETE FROM bunch_suspensions")
    }

    @Test
    fun `bunch followed by one followed bunch gets that bunch as the reason`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val middle = publicBunch("Walkers", bundle = false)
        val candidate = publicBunch("Candidate")
        follow(mine, middle)
        follow(middle, candidate)

        val item = recommendations.recommend(viewer).items.single()

        assertThat(item.bunch.id).isEqualTo(candidate)
        assertThat(item.reason.type).isEqualTo(RecommendationReasonType.FOLLOWED_BY_ONE)
        assertThat(item.reason.bunchName).isEqualTo("Walkers")
        assertThat(item.reason.message).isEqualTo("Walkers 번치가 팔로우해요")
        assertThat(item.introduction).isNotBlank()
    }

    @Test
    fun `more following bunches come first and are counted in the reason`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val m1 = publicBunch("MidOne", bundle = false)
        val m2 = publicBunch("MidTwo", bundle = false)
        val few = publicBunch("Few")
        val many = publicBunch("Many")
        listOf(m1, m2).forEach { follow(mine, it) }
        follow(m1, few)
        follow(m1, many)
        follow(m2, many)

        val items = recommendations.recommend(viewer).items

        assertThat(items.map { it.bunch.id }).containsExactly(many, few)
        assertThat(items.first().reason.type).isEqualTo(RecommendationReasonType.FOLLOWED_BY_MANY)
        assertThat(items.first().reason.count).isEqualTo(2)
        assertThat(items.first().reason.message).isEqualTo("팔로우한 번치 2곳이 팔로우해요")
    }

    @Test
    fun `a suspended bunch is not named as the reason and not counted`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val visible = publicBunch("Walkers", bundle = false)
        val suspended = publicBunch("Restricted", bundle = false)
        val candidate = publicBunch("Candidate")
        listOf(visible, suspended).forEach { follow(mine, it) }
        follow(visible, candidate)
        follow(suspended, candidate)
        suspend(suspended)

        val item = recommendations.recommend(viewer).items.single()

        assertThat(item.reason.type).isEqualTo(RecommendationReasonType.FOLLOWED_BY_ONE)
        assertThat(item.reason.bunchName).isEqualTo("Walkers")
    }

    @Test
    fun `a bunch known only through a suspended bunch falls back to the recent bundle reason`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val suspended = publicBunch("Restricted", bundle = false)
        val candidate = publicBunch("Candidate")
        follow(mine, suspended)
        follow(suspended, candidate)
        suspend(suspended)

        val item = recommendations.recommend(viewer).items.single()

        assertThat(item.bunch.id).isEqualTo(candidate)
        assertThat(item.reason.type).isEqualTo(RecommendationReasonType.RECENT_BUNDLE)
        assertThat(item.reason.bunchName).isNull()
    }

    @Test
    fun `member relation comes after follow relation and names the first member by role`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val middle = publicBunch("Mid", bundle = false)
        val byFollow = publicBunch("ByFollow")
        val byMember = publicBunch("ByMember")
        follow(mine, middle)
        follow(middle, byFollow)
        val shared = member()
        join(mine, shared)
        join(byMember, shared)
        val sharedToo = member()
        join(mine, sharedToo)
        join(byMember, sharedToo)
        jdbc.update(
            "UPDATE bunch_memberships SET role = 'CO_OWNER' WHERE bunch_id = ? AND member_id = ?",
            byMember,
            sharedToo
        )

        val items = recommendations.recommend(viewer).items

        assertThat(items.map { it.bunch.id }).containsExactly(byFollow, byMember)
        val reason = items.last().reason
        assertThat(reason.type).isEqualTo(RecommendationReasonType.MEMBER_IN)
        assertThat(reason.nickname).isEqualTo(nickname(sharedToo))
        assertThat(reason.message).isEqualTo("${nickname(sharedToo)}님이 속한 번치예요")
    }

    @Test
    fun `list is filled with bunches that published in the last 14 days`() {
        val viewer = member()
        create(viewer, "Mine")
        val recentOne = publicBunch("Recent")
        val old = publicBunch("Old", publishedDaysAgo = 20)

        val items = recommendations.recommend(viewer).items

        assertThat(items.map { it.bunch.id }).containsExactly(recentOne)
        assertThat(items.single().reason.type).isEqualTo(RecommendationReasonType.RECENT_BUNDLE)
        assertThat(items.single().reason.message).isEqualTo("최근에 새 번들을 올렸어요")
        assertThat(old).isNotEqualTo(recentOne)
    }

    @Test
    fun `at most three are given and fewer is fine`() {
        val viewer = member()
        create(viewer, "Mine")
        List(5) { publicBunch("Fill$it") }

        assertThat(recommendations.recommend(viewer, Random(1)).items).hasSize(3)
        jdbc.update("DELETE FROM bunches WHERE name <> 'Mine' AND name <> 'Fill0'")
        assertThat(recommendations.recommend(viewer).items).hasSize(1)
        jdbc.update("DELETE FROM bunches WHERE name = 'Fill0'")
        assertThat(recommendations.recommend(viewer).items).isEmpty()
    }

    @Test
    fun `member without a bunch gets only recent public bunches`() {
        val viewer = member()
        val recentOne = publicBunch("Recent")

        val items = recommendations.recommend(viewer).items

        assertThat(items.map { it.bunch.id }).containsExactly(recentOne)
        assertThat(items.single().reason.type).isEqualTo(RecommendationReasonType.RECENT_BUNDLE)
    }

    @Test
    fun `followed requested current blocked suspended hidden and private bunches are not candidates`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val followed = publicBunch("Followed")
        val requested = publicBunch("Requested")
        val blocked = publicBunch("Blocked")
        val blocking = publicBunch("Blocking")
        val suspended = publicBunch("Suspended")
        val hidden = publicBunch("Hidden")
        val privateBunch = publicBunch("Private")
        val noPublicBundle = publicBunch("NoPublic", bundleVisibility = "PRIVATE")
        val draftOnly = publicBunch("DraftOnly", bundleStatus = "DRAFT")
        val bundleHidden = publicBunch("BundleHidden")
        val kept = publicBunch("Kept")
        follow(mine, followed)
        follow(mine, requested, status = "PENDING")
        block(mine, blocked, viewer)
        block(blocking, mine, viewer)
        suspend(suspended)
        jdbc.update(
            "INSERT INTO feed_content_hides (target_kind, target_id, reason, created_at) " +
                "VALUES ('BUNCH', ?, 'op', now())",
            hidden
        )
        jdbc.update("UPDATE bunches SET visibility = 'PRIVATE' WHERE id = ?", privateBunch)
        jdbc.update(
            "INSERT INTO feed_content_hides (target_kind, target_id, reason, created_at) " +
                "SELECT 'BUNDLE', id, 'op', now() FROM bundles WHERE bunch_id = ?",
            bundleHidden
        )

        val items = recommendations.recommend(viewer, Random(7)).items

        assertThat(items.map { it.bunch.id }).containsExactly(kept)
        assertThat(noPublicBundle).isNotEqualTo(draftOnly)
    }

    @Test
    fun `another bunch of mine can be recommended`() {
        val viewer = member()
        create(viewer, "Mine")
        val other = create(viewer, "MineToo").id
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", other)
        bundle(other, "PUBLIC", "PUBLISHED", 0)
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() - interval '1 hour' WHERE bunch_id = ?", other)

        assertThat(recommendations.recommend(viewer).items.map { it.bunch.id }).containsExactly(other)
    }

    @Test
    fun `bunch whose only public bundle was hidden is not a candidate`() {
        val viewer = member()
        create(viewer, "Mine")
        val hidden = publicBunch("HiddenBundle")
        val kept = publicBunch("KeptBundle")
        jdbc.update("UPDATE bundles SET hidden_at = now() WHERE bunch_id = ?", hidden)

        val items = recommendations.recommend(viewer, Random(3)).items

        assertThat(items.map { it.bunch.id }).containsExactly(kept)
    }

    @Test
    fun `suspended and withdrawn members do not make a member relation`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val bySuspended = publicBunch("BySuspended")
        val byWithdrawn = publicBunch("ByWithdrawn")
        val suspended = member()
        val withdrawn = member()
        listOf(suspended, withdrawn).forEach { join(mine, it) }
        join(bySuspended, suspended)
        join(byWithdrawn, withdrawn)
        jdbc.update("UPDATE members SET account_status = 'SUSPENDED' WHERE id = ?", suspended)
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", withdrawn)

        val items = recommendations.recommend(viewer, Random(5)).items

        assertThat(items.map { it.bunch.id }).containsExactlyInAnyOrder(bySuspended, byWithdrawn)
        assertThat(items.map { it.reason.type }).containsOnly(RecommendationReasonType.RECENT_BUNDLE)
    }

    @Test
    fun `a bunch the operator hid is not named as the reason and not counted`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val visible = publicBunch("Walkers", bundle = false)
        val hidden = publicBunch("Taken Down", bundle = false)
        val candidate = publicBunch("Candidate")
        listOf(visible, hidden).forEach { follow(mine, it) }
        follow(visible, candidate)
        follow(hidden, candidate)
        hide(hidden)

        val item = recommendations.recommend(viewer).items.single()

        assertThat(item.reason.type).isEqualTo(RecommendationReasonType.FOLLOWED_BY_ONE)
        assertThat(item.reason.bunchName).isEqualTo("Walkers")
        assertThat(item.reason.message).doesNotContain("Taken Down")
    }

    @Test
    fun `a bunch known only through a hidden bunch falls back to the recent bundle reason`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val hidden = publicBunch("Taken Down", bundle = false)
        val candidate = publicBunch("Candidate")
        follow(mine, hidden)
        follow(hidden, candidate)
        hide(hidden)

        val item = recommendations.recommend(viewer).items.single()

        assertThat(item.bunch.id).isEqualTo(candidate)
        assertThat(item.reason.type).isEqualTo(RecommendationReasonType.RECENT_BUNDLE)
        assertThat(item.reason.bunchName).isNull()
    }

    @Test
    fun `a bunch known only through a hidden bunch does not take the places of the known ones first`() {
        val viewer = member()
        val mine = create(viewer, "Mine").id
        val hidden = publicBunch("Taken Down", bundle = false)
        follow(mine, hidden)
        hide(hidden)
        val throughHidden = List(3) { publicBunch("Via$it") }
        val recentOnly = List(3) { publicBunch("Recent$it") }
        throughHidden.forEach { follow(hidden, it) }

        // Known bunches come before the recent ones, so if the hidden bunch still made three of them known, those
        // three would be given every time. With no real relation all six compete, whatever the draw is.
        val given = (1L..20L).flatMap { seed ->
            recommendations.recommend(viewer, Random(seed)).items.map { it.bunch.id }
        }

        assertThat(given).containsAnyElementsOf(recentOnly)
        assertThat(given).containsAnyElementsOf(throughHidden)
    }

    @Test
    fun `a bunch deleted while the list is built is left out and the rest is still given`() {
        val viewer = member()
        create(viewer, "Mine")
        val kept = publicBunch("Kept")
        val gone = publicBunch("Gone")
        // Both are chosen, then one is deleted before its card is read.
        doAnswer {
            deleteFromOtherConnection(gone)
            bunchRepository.findAllById(it.getArgument<Collection<Long>>(0))
        }.`when`(cards).findCardBunches(anyCollection())

        val items = recommendations.recommend(viewer, Random(2)).items

        assertThat(items.map { it.bunch.id }).containsExactly(kept)
    }

    // The service reads in a read-only transaction of this thread, so another connection deletes, as a request would.
    private fun deleteFromOtherConnection(bunchId: Long) {
        val delete = CompletableFuture.runAsync { jdbc.update("DELETE FROM bunches WHERE id = ?", bunchId) }
        delete.get(10, TimeUnit.SECONDS)
    }

    private fun hide(bunchId: Long) {
        jdbc.update(
            "INSERT INTO feed_content_hides (target_kind, target_id, reason, created_at) " +
                "VALUES ('BUNCH', ?, 'op', now())",
            bunchId
        )
    }

    private fun publicBunch(
        name: String,
        bundle: Boolean = true,
        publishedDaysAgo: Int = 0,
        bundleVisibility: String = "PUBLIC",
        bundleStatus: String = "PUBLISHED"
    ): Long {
        val id = create(member(), name).id
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", id)
        if (bundle) bundle(id, bundleVisibility, bundleStatus, publishedDaysAgo)
        return id
    }

    private fun bundle(bunchId: Long, visibility: String, status: String, publishedDaysAgo: Int) {
        val owner = jdbc.queryForObject(
            "SELECT member_id FROM bunch_memberships WHERE bunch_id = ? ORDER BY id LIMIT 1",
            Long::class.java,
            bunchId
        )
        jdbc.update(
            """INSERT INTO bundles
                (bunch_id, created_by, status, title, visibility, created_at, updated_at, published_at)
                VALUES (?, ?, ?, 'fixture', ?, now() - make_interval(days => ?), now() - make_interval(days => ?),
                    CASE WHEN ? = 'PUBLISHED' THEN now() - make_interval(days => ?) ELSE NULL END)""",
            bunchId,
            owner,
            status,
            visibility,
            publishedDaysAgo,
            publishedDaysAgo,
            status,
            publishedDaysAgo
        )
    }

    private fun follow(followerId: Long, followedId: Long, status: String = "APPROVED") {
        val owner = jdbc.queryForObject(
            "SELECT member_id FROM bunch_memberships WHERE bunch_id = ? ORDER BY id LIMIT 1",
            Long::class.java,
            followerId
        )
        jdbc.update(
            """INSERT INTO bunch_follows
                (follower_bunch_id, followed_bunch_id, status, created_by_member_id, created_at, approved_at)
                VALUES (?, ?, ?, ?, now(), CASE WHEN ? = 'APPROVED' THEN now() ELSE NULL END)""",
            followerId,
            followedId,
            status,
            owner,
            status
        )
    }

    private fun join(bunchId: Long, memberId: Long) {
        jdbc.update(
            "INSERT INTO bunch_memberships " +
                "(bunch_id, member_id, role, status, joined_at, last_used_at, role_granted_at) " +
                "VALUES (?, ?, 'MEMBER', 'ACTIVE', now(), now() - interval '1 hour', now())",
            bunchId,
            memberId
        )
    }

    private fun suspend(bunchId: Long) {
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'DAYS_7', now() - interval '1 day', now() + interval '6 days')",
            bunchId
        )
    }

    private fun block(blockerId: Long, blockedId: Long, memberId: Long) {
        jdbc.update(
            "INSERT INTO bunch_blocks (blocker_bunch_id, blocked_bunch_id, created_by_member_id, created_at) " +
                "VALUES (?, ?, ?, now())",
            blockerId,
            blockedId,
            memberId
        )
    }

    private fun nickname(memberId: Long): String =
        jdbc.queryForObject("SELECT nickname FROM members WHERE id = ?", String::class.java, memberId)!!
}
