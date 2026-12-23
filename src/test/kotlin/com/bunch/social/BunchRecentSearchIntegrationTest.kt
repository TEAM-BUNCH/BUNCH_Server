package com.bunch.social

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.social.application.BunchRecentSearchService
import com.bunch.social.application.BunchSocialService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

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
        jdbc.update(
            "INSERT INTO bunch_blocks (blocker_bunch_id, blocked_bunch_id, created_by_member_id, created_at) " +
                "VALUES (?, ?, ?, now())",
            current,
            blocked,
            viewer
        )
        jdbc.update(
            "INSERT INTO bunch_blocks (blocker_bunch_id, blocked_bunch_id, created_by_member_id, created_at) " +
                "VALUES (?, ?, ?, now())",
            blocking,
            current,
            viewer
        )
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'DAYS_7', now() - interval '1 day', now() + interval '6 days')",
            suspended
        )

        assertThat(recent.list(viewer).items.map { it.bunch.id }).containsExactly(kept)
    }

    @Test
    fun `unavailable bunch cannot be saved`() {
        val viewer = member()
        val current = create(viewer, "Mine").id
        val blocked = other("blocked")
        jdbc.update(
            "INSERT INTO bunch_blocks (blocker_bunch_id, blocked_bunch_id, created_by_member_id, created_at) " +
                "VALUES (?, ?, ?, now())",
            current,
            blocked,
            viewer
        )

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

    private fun other(name: String): Long = create(member(), name).id
}
