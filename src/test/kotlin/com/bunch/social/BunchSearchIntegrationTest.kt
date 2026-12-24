package com.bunch.social

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.social.api.dto.FollowState
import com.bunch.social.application.BunchSearchService
import com.bunch.social.application.BunchSocialService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BunchSearchIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var search: BunchSearchService

    @Autowired
    private lateinit var social: BunchSocialService

    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Test
    fun `search is served over http to a signed in member`() {
        val viewer = member()
        val found = bunch("overHttp")
        val pair = tokens.generateToken(viewer, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(sessionId, viewer, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())

        try {
            mvc.perform(
                get("/api/v1/bunches/search")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer ${pair.accessToken}")
                    .param("query", "over")
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.data.items[0].bunch.id").value(found))
                .andExpect(jsonPath("$.data.items[0].followState").value("NONE"))
                .andExpect(jsonPath("$.data.items[0].current").value(false))
        } finally {
            sessions.delete(sessionId, viewer)
        }
    }

    @Test
    fun `exact then prefix then contained names are listed and each step follows follower count`() {
        val owner = member()
        val contained = bunch("xxSpot")
        val prefixFew = bunch("spotAAA")
        val prefixMany = bunch("SpotBBB")
        val exact = bunch("Spot")
        bunch("other")
        follow(prefixMany)

        val result = search.search(owner, "  sPoT  ", 0, 20)

        assertThat(result.items.map { it.bunch.id }).containsExactly(exact, prefixMany, prefixFew, contained)
        assertThat(result.items.map { it.followState }).containsOnly(FollowState.NONE)
        assertThat(result.totalElements).isEqualTo(4)
    }

    @Test
    fun `follow state and current mark follow the current bunch`() {
        val viewer = member()
        val current = create(viewer, "findMine").id
        val following = bunch("findOpen")
        makePublic(following)
        val requested = bunch("findClosed")
        social.follow(viewer, current, following)
        social.follow(viewer, current, requested)

        val items = search.search(viewer, "find", 0, 20).items.associateBy { it.bunch.id }

        assertThat(items.getValue(current).current).isTrue()
        assertThat(items.getValue(following).followState).isEqualTo(FollowState.FOLLOWING)
        assertThat(items.getValue(following).followId).isNotNull()
        assertThat(items.getValue(requested).followState).isEqualTo(FollowState.REQUESTED)
        assertThat(items.getValue(requested).introduction).isNotBlank()
    }

    @Test
    fun `blocked suspended and hidden bunches are not listed`() {
        val viewer = member()
        val current = create(viewer, "Viewer").id
        val visible = bunch("keepA")
        val blockedByMe = bunch("keepB")
        val blockingMe = bunch("keepC")
        val suspended = bunch("keepD")
        val expired = bunch("keepE")
        val hidden = bunch("keepF")
        block(current, blockedByMe, viewer)
        block(blockingMe, current, viewer)
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'DAYS_7', now() - interval '1 day', now() + interval '6 days')",
            suspended
        )
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'DAYS_7', now() - interval '10 days', now() - interval '3 days')",
            expired
        )
        jdbc.update(
            "INSERT INTO feed_content_hides (target_kind, target_id, reason, created_at) VALUES ('BUNCH', ?, 'operator', now())",
            hidden
        )

        val result = search.search(viewer, "keep", 0, 20)

        assertThat(result.items.map { it.bunch.id }).containsExactlyInAnyOrder(visible, expired)
    }

    @Test
    fun `results continue on the next page and a member without a bunch can search`() {
        val viewer = member()
        val all = List(3) { bunch("page$it") }

        val first = search.search(viewer, "page", 0, 2)
        val second = search.search(viewer, "page", 1, 2)

        assertThat(first.hasNext).isTrue()
        assertThat(second.hasNext).isFalse()
        assertThat((first.items + second.items).map { it.bunch.id }).containsExactlyElementsOf(all)
    }

    @Test
    fun `pattern characters are literal and invalid input is rejected`() {
        val viewer = member()
        bunch("plain")

        assertThat(search.search(viewer, "%", 0, 20).items).isEmpty()
        assertThat(search.search(viewer, "_", 0, 20).items).isEmpty()
        assertError(ErrorCode.INVALID_INPUT) { search.search(viewer, "   ", 0, 20) }
        assertError(ErrorCode.INVALID_INPUT) { search.search(viewer, "a".repeat(13), 0, 20) }
        assertError(ErrorCode.INVALID_INPUT) { search.search(viewer, "plain", 0, 51) }
        assertError(ErrorCode.INVALID_INPUT) { search.search(viewer, "plain", -1, 20) }
    }

    private fun bunch(name: String): Long = create(member(), name).id

    private fun follow(targetId: Long) {
        val follower = member()
        val own = create(follower).id
        social.follow(follower, own, targetId)
        jdbc.update(
            "UPDATE bunch_follows SET status = 'APPROVED', approved_by_member_id = ?, approved_at = now() " +
                "WHERE follower_bunch_id = ? AND followed_bunch_id = ?",
            follower,
            own,
            targetId
        )
    }

    private fun makePublic(bunchId: Long) {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", bunchId)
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
}
