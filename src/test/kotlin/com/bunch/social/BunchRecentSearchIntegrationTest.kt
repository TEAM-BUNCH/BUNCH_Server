package com.bunch.social

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.social.application.BunchRecentSearchService
import com.bunch.social.application.BunchSocialAccessService
import com.bunch.social.application.FeedAccessService
import com.bunch.social.application.BunchSocialService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BunchRecentSearchIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var recent: BunchRecentSearchService

    @Autowired
    private lateinit var social: BunchSocialService

    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @MockitoSpyBean
    private lateinit var socialAccess: BunchSocialAccessService

    @MockitoSpyBean
    private lateinit var feedAccess: FeedAccessService

    // A suspension record stays when its bunch is deleted, so the shared cleanup does not remove it.
    @AfterEach
    fun removeSuspensions() {
        jdbc.update("DELETE FROM bunch_suspensions")
    }

    @Test
    fun `recent searches and recommendations are served over http`() {
        val viewer = member()
        create(viewer, "Mine")
        val first = other("httpFirst")
        val second = other("httpSecond")
        val pair = tokens.generateToken(viewer, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(sessionId, viewer, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())
        val bearer = "Bearer ${pair.accessToken}"

        try {
            mvc.perform(put("/api/v1/bunches/recent-searches/$first").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk)
            mvc.perform(put("/api/v1/bunches/recent-searches/$second").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk)
            mvc.perform(get("/api/v1/bunches/recent-searches").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.items[0].bunch.id").value(second))
                .andExpect(jsonPath("$.data.items[0].introduction").isNotEmpty)
                .andExpect(jsonPath("$.data.items[1].bunch.id").value(first))
            mvc.perform(delete("/api/v1/bunches/recent-searches/$second").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk)
            mvc.perform(get("/api/v1/bunches/recent-searches").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(jsonPath("$.data.items.length()").value(1))
            mvc.perform(delete("/api/v1/bunches/recent-searches").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk)
            mvc.perform(get("/api/v1/bunches/recent-searches").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(jsonPath("$.data.items.length()").value(0))
            mvc.perform(get("/api/v1/bunches/recommendations").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.items").isArray)
            mvc.perform(put("/api/v1/bunches/recent-searches/abc").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isBadRequest)
        } finally {
            sessions.delete(sessionId, viewer)
        }
    }

    @Test
    fun `requests without a token are rejected`() {
        mvc.perform(get("/api/v1/bunches/recent-searches")).andExpect(status().isUnauthorized)
        mvc.perform(put("/api/v1/bunches/recent-searches/1")).andExpect(status().isUnauthorized)
        mvc.perform(delete("/api/v1/bunches/recent-searches/1")).andExpect(status().isUnauthorized)
        mvc.perform(delete("/api/v1/bunches/recent-searches")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/v1/bunches/recommendations")).andExpect(status().isUnauthorized)
    }

    @Test
    fun `latest opened bunch is on top and opening again moves it up`() {
        val viewer = member()
        create(viewer, "Mine")
        val first = other("first")
        val second = other("second")

        recent.save(viewer, first)
        recent.save(viewer, second)
        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(second, first)

        recent.save(viewer, first)
        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(first, second)
        assertThat(recent.list(viewer).items.first().introduction).isNotBlank()
    }

    @Test
    fun `only the latest ten are kept`() {
        val viewer = member()
        create(viewer, "Mine")
        val targets = List(11) { other("t$it") }

        targets.forEach { recent.save(viewer, it) }

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactlyElementsOf(targets.drop(1).reversed())
        assertThat(count("bunch_recent_searches")).isEqualTo(10)
    }

    @Test
    fun `lists are kept apart per current bunch`() {
        val viewer = member()
        val a = create(viewer, "MineA").id
        val target = other("target")
        recent.save(viewer, target)
        val b = create(viewer, "MineB").id
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() + interval '1 minute' WHERE bunch_id = ?", b)

        assertThat(recent.list(viewer).items).isEmpty()
        recent.save(viewer, target)
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() + interval '2 minutes' WHERE bunch_id = ?", a)
        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(target)
        assertThat(count("bunch_recent_searches")).isEqualTo(2)
    }

    @Test
    fun `current bunch is not kept and another bunch of mine is`() {
        val viewer = member()
        val current = create(viewer, "MineA").id
        val mine = create(viewer, "MineB").id
        jdbc.update(
            "UPDATE bunch_memberships SET last_used_at = now() + interval '1 minute' WHERE bunch_id = ?",
            current
        )

        recent.save(viewer, current)
        assertThat(count("bunch_recent_searches")).isZero()
        recent.save(viewer, mine)

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(mine)
    }

    @Test
    fun `list shows the latest information of a bunch`() {
        val viewer = member()
        create(viewer, "Mine")
        val target = other("before")
        recent.save(viewer, target)

        jdbc.update(
            "UPDATE bunches SET name = 'after', introduction = 'new intro', visibility = 'PUBLIC' WHERE id = ?",
            target
        )

        val item = recent.list(viewer).items.single()
        assertThat(item.bunch.name).isEqualTo("after")
        assertThat(item.introduction).isEqualTo("new intro")
        assertThat(item.bunch.visibility.name).isEqualTo("PUBLIC")
    }

    @Test
    fun `deleted blocked and suspended bunches are hidden`() {
        val viewer = member()
        val current = create(viewer, "Mine").id
        val kept = other("kept")
        val deleted = other("deleted")
        val blocked = other("blocked")
        val blocking = other("blocking")
        val suspended = other("suspended")
        listOf(kept, deleted, blocked, blocking, suspended).forEach { recent.save(viewer, it) }

        jdbc.update("DELETE FROM bunches WHERE id = ?", deleted)
        block(current, blocked, viewer)
        block(blocking, current, viewer)
        suspend(suspended)

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(kept)
    }

    @Test
    fun `unavailable bunch cannot be saved`() {
        val viewer = member()
        val current = create(viewer, "Mine").id
        val blocked = other("blocked")
        block(current, blocked, viewer)

        assertError(ErrorCode.BUNCH_PROFILE_UNAVAILABLE) { recent.save(viewer, blocked) }
        assertError(ErrorCode.BUNCH_PROFILE_UNAVAILABLE) { recent.save(viewer, 999_999_999L) }
        assertError(ErrorCode.INVALID_INPUT) { recent.save(viewer, 0) }
    }

    @Test
    fun `one or all can be deleted`() {
        val viewer = member()
        create(viewer, "Mine")
        val a = other("a")
        val b = other("b")
        val c = other("c")
        listOf(a, b, c).forEach { recent.save(viewer, it) }

        recent.delete(viewer, b)
        recent.delete(viewer, b)
        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(c, a)

        recent.deleteAll(viewer)
        assertThat(recent.list(viewer).items).isEmpty()
    }

    @Test
    fun `member without a bunch gets an empty list and cannot save`() {
        val viewer = member()
        val target = other("target")

        assertThat(recent.list(viewer).items).isEmpty()
        assertError(ErrorCode.CURRENT_BUNCH_REQUIRED) { recent.save(viewer, target) }
        assertError(ErrorCode.CURRENT_BUNCH_REQUIRED) { recent.delete(viewer, target) }
        assertError(ErrorCode.CURRENT_BUNCH_REQUIRED) { recent.deleteAll(viewer) }
    }

    @Test
    fun `cancelling a follow keeps the follow of the other bunch`() {
        val aOwner = member()
        val bOwner = member()
        val a = create(aOwner, "AAA").id
        val b = create(bOwner, "BBB").id
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id IN (?, ?)", a, b)
        val ab = social.follow(aOwner, a, b)
        val ba = social.follow(bOwner, b, a)

        social.cancel(aOwner, a, b, ab.followId!!)

        assertThat(count("bunch_follows")).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT id FROM bunch_follows", Long::class.java)).isEqualTo(ba.followId)
        assertThat(ab.followId).isNotEqualTo(ba.followId)
    }

    @Test
    fun `a bunch hidden for a while comes back when the cause is gone`() {
        val viewer = member()
        val current = create(viewer, "Mine").id
        val blocked = other("blocked")
        val suspended = other("suspended")
        val kept = other("kept")
        listOf(kept, blocked, suspended).forEach { recent.save(viewer, it) }
        block(current, blocked, viewer)
        suspend(suspended)
        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(kept)

        jdbc.update("DELETE FROM bunch_blocks")
        release(suspended)

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(suspended, blocked, kept)
    }

    @Test
    fun `bunches that are hidden still take their places of the ten`() {
        val viewer = member()
        val current = create(viewer, "Mine").id
        val targets = List(10) { other("t$it") }
        targets.forEach { recent.save(viewer, it) }
        block(current, targets[5], viewer)
        assertThat(recent.list(viewer).items).hasSize(9)

        val newest = other("newest")
        recent.save(viewer, newest)

        assertThat(count("bunch_recent_searches")).isEqualTo(10)
        val shown = listOf(newest) + listOf(9, 8, 7, 6, 4, 3, 2, 1).map { targets[it] }
        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactlyElementsOf(shown)
    }

    @Test
    fun `a suspended current bunch keeps and removes nothing even when the request got past the interceptor`() {
        val viewer = member()
        val current = create(viewer, "Mine").id
        val target = other("target")
        recent.save(viewer, target)
        suspend(current)

        assertError(ErrorCode.BUNCH_SUSPENDED) { recent.save(viewer, other("another")) }
        assertError(ErrorCode.BUNCH_SUSPENDED) { recent.delete(viewer, target) }
        assertError(ErrorCode.BUNCH_SUSPENDED) { recent.deleteAll(viewer) }
        assertThat(count("bunch_recent_searches")).isEqualTo(1)

        release(current)
        recent.delete(viewer, target)
        assertThat(count("bunch_recent_searches")).isZero()
    }

    @Test
    fun `saves of one member at the same time never leave more than ten`() {
        val viewer = member()
        create(viewer, "Mine")
        val targets = List(24) { other("c$it") }

        repeat(5) {
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(targets.size)
            try {
                val saves = targets.map { target ->
                    pool.submit {
                        start.await()
                        recent.save(viewer, target)
                    }
                }
                start.countDown()
                saves.forEach { it.get(30, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

            assertThat(count("bunch_recent_searches")).isEqualTo(10)
            assertThat(recent.list(viewer).items).hasSize(10)
            recent.deleteAll(viewer)
        }
    }

    @Test
    fun `the current bunch is decided once so a switch in between does not change whose blocks apply`() {
        val viewer = member()
        val first = create(viewer, "First").id
        val second = create(viewer, "Second").id
        val target = other("target")
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() - interval '1 hour' WHERE bunch_id = ?", second)
        recent.save(viewer, target)
        val inFirst = socialAccess.current(viewer)!!
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() + interval '1 hour' WHERE bunch_id = ?", second)
        val inSecond = socialAccess.current(viewer)!!
        // Only the second bunch blocks the target. The first call finds the first bunch, any later one the second.
        block(second, target, viewer)
        doReturn(inFirst, inSecond).`when`(socialAccess).current(viewer)

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(target)
        assertThat(first).isEqualTo(inFirst.bunch.id)
    }

    @Test
    fun `saving is judged for the bunch it is kept for even when the current bunch switches in between`() {
        val viewer = member()
        val first = create(viewer, "First").id
        val second = create(viewer, "Second").id
        val target = other("target")
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() - interval '1 hour' WHERE bunch_id = ?", second)
        val inFirst = socialAccess.current(viewer)!!
        jdbc.update("UPDATE bunch_memberships SET last_used_at = now() + interval '1 hour' WHERE bunch_id = ?", second)
        val inSecond = socialAccess.current(viewer)!!
        block(second, target, viewer)
        doReturn(inFirst, inSecond).`when`(socialAccess).current(viewer)

        recent.save(viewer, target)

        assertThat(count("bunch_recent_searches WHERE bunch_id = $first AND target_bunch_id = $target")).isEqualTo(1)
        assertThat(count("bunch_recent_searches WHERE bunch_id = $second")).isZero()
    }

    @Test
    fun `a bunch deleted while the list is built is left out and the rest is still given`() {
        val viewer = member()
        create(viewer, "Mine")
        val kept = other("kept")
        val gone = other("gone")
        recent.save(viewer, kept)
        recent.save(viewer, gone)
        // The bunch is found visible and is deleted before its card is read.
        doAnswer {
            val visible = it.callRealMethod()
            deleteFromOtherConnection(gone)
            visible
        }.`when`(feedAccess).visibleBunchIdsForBunch(anyLong(), anyCollection())

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(kept)
    }

    @Test
    fun `removing the records of a member keeps those of other members`() {
        val viewer = member()
        val guest = member()
        create(viewer, "Mine")
        create(guest, "Theirs")
        val target = other("target")
        recent.save(viewer, target)
        recent.save(guest, target)

        recent.removeAllOf(viewer)

        assertThat(count("bunch_recent_searches WHERE member_id = $viewer")).isZero()
        assertThat(count("bunch_recent_searches WHERE member_id = $guest")).isEqualTo(1)
    }

    // The service reads in a read-only transaction of this thread, so another connection deletes, as a request would.
    private fun deleteFromOtherConnection(bunchId: Long) {
        val delete = CompletableFuture.runAsync { jdbc.update("DELETE FROM bunches WHERE id = ?", bunchId) }
        delete.get(10, TimeUnit.SECONDS)
    }

    private fun block(blocker: Long, blocked: Long, memberId: Long) {
        jdbc.update(
            "INSERT INTO bunch_blocks (blocker_bunch_id, blocked_bunch_id, created_by_member_id, created_at) " +
                "VALUES (?, ?, ?, now())",
            blocker,
            blocked,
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

    private fun release(bunchId: Long) {
        jdbc.update("UPDATE bunch_suspensions SET released_at = now() WHERE bunch_id = ?", bunchId)
    }

    private fun other(name: String): Long = create(member(), name).id
}
