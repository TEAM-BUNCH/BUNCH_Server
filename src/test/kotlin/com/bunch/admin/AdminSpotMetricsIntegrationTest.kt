package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.feed.domain.SpotPeriod
import com.bunch.feed.application.AdvertisementService
import com.bunch.feed.infra.SpotMetricsScheduler
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
import com.bunch.global.security.TokenProvider
import com.bunch.kok.application.KokService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminSpotMetricsIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var accounts: AdminAccountRepository

    @Autowired
    private lateinit var adminSessions: AdminSessionRedisRepository

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Autowired
    private lateinit var advertisements: AdvertisementService

    @Autowired
    private lateinit var pins: KokService

    @Autowired
    private lateinit var scheduler: SpotMetricsScheduler

    private var admin: AdminAccount? = null
    private var adminToken: String? = null
    private val ownSessions = mutableListOf<Pair<String, Long>>()
    private val today: LocalDate get() = SpotPeriod.today(Instant.now())

    @BeforeEach
    fun prepare() {
        jdbc.update("DELETE FROM spot_drafts")
        jdbc.update("DELETE FROM feed_advertisements")
    }

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM pinned_places")
        jdbc.update("DELETE FROM spot_drafts")
        jdbc.update("DELETE FROM feed_advertisements")
        ownSessions.forEach { (sessionId, memberId) -> sessions.delete(sessionId, memberId) }
        ownSessions.clear()
        adminToken?.let { adminSessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `the app counts each showing and each press that opens a link`() {
        val linked = spot(link = "https://example.com/reserve")
        val unlinked = spot()
        // A member without a bunch sees the feed too.
        val bearer = bearer(member())

        repeat(3) { record(linked, "impressions", bearer).andExpect(status().isOk) }
        record(linked, "clicks", bearer).andExpect(status().isOk)
        record(unlinked, "clicks", bearer).andExpect(status().isOk)
        val viewer = member()
        concurrently(List(5) { { advertisements.recordImpression(viewer, linked) } }).forEach { it.getOrThrow() }

        assertThat(counter(linked, "impressions")).isEqualTo(8)
        assertThat(counter(linked, "clicks")).isEqualTo(1)
        assertThat(count("spot_counters")).isEqualTo(1)
    }

    @Test
    fun `nothing is counted for a card the member cannot see`() {
        val hidden = spot()
        val scheduled = spot(start = today.plusDays(2))
        val member = member()
        advertisements.hide(member, hidden)
        val bearer = bearer(member)

        listOf("impressions", "clicks").forEach { kind ->
            listOf(hidden, scheduled, 999999999L).forEach { id ->
                record(id, kind, bearer).andExpect(status().isNotFound)
            }
            record(0, kind, bearer).andExpect(status().isBadRequest)
            record(hidden, kind, bearer(member(false))).andExpect(status().isForbidden)
            mvc.perform(post("/api/v1/feed/advertisements/$hidden/$kind")).andExpect(status().isUnauthorized)
        }
        assertThat(count("spot_counters")).isZero()
    }

    @Test
    fun `a bunch counts once for the kok that is there and once for hiding`() {
        val id = spot()
        val owner = member()
        val first = create(owner)
        val mate = member()
        join(mate, issue(owner, first.id))
        val other = member()
        create(other)
        val pin = advertisements.pin(owner, id)
        advertisements.pin(other, id)
        val viewers = listOf(member(), member(), member())
        val hiding = viewers[0]
        create(hiding)
        val hidingMate = viewers[1]
        join(hidingMate, issue(hiding, bunchOf(hiding)))
        // Two members of one bunch, a member of another and a member without one.
        listOf(hiding, hidingMate, mate, viewers[2]).forEach { advertisements.hide(it, id) }

        // Nothing is shown before the hourly work.
        assertThat(detail(id)["performance"]["aggregatedAt"].isNull).isTrue()
        assertThat(row(id)["kokBunches"].asLong()).isZero()

        scheduler.aggregate()

        assertThat(row(id)["kokBunches"].asLong()).isEqualTo(2)
        assertThat(row(id)["hiddenBunches"].asLong()).isEqualTo(2)
        assertThat(detail(id)["performance"]["aggregatedAt"].isNull).isFalse()

        pins.unpin(owner, pin.id)
        assertThat(detail(id)["performance"]["kokBunches"].asLong()).isEqualTo(2)
        scheduler.aggregate()
        assertThat(detail(id)["performance"]["kokBunches"].asLong()).isEqualTo(1)
    }

    @Test
    fun `the detail works out the daily average and the rates of the impressions`() {
        val id = spot(start = today.minusDays(8), end = today.plusDays(1))
        jdbc.update("INSERT INTO spot_counters (advertisement_id, impressions, clicks) VALUES (?, 3000, 1)", id)
        val owner = member()
        create(owner)
        advertisements.pin(owner, id)
        advertisements.hide(owner, id)
        scheduler.aggregate()

        val performance = detail(id)["performance"]

        assertThat(performance["startDate"].asText()).isEqualTo(today.minusDays(8).toString())
        assertThat(performance["lastDate"].asText()).isEqualTo(today.toString())
        assertThat(performance["elapsedDays"].asLong()).isEqualTo(9)
        assertThat(performance["impressions"].asLong()).isEqualTo(3000)
        assertThat(performance["dailyAverageImpressions"].asLong()).isEqualTo(333)
        // One decimal place, two under 0.1%.
        assertThat(performance["clickRate"].decimalValue()).isEqualByComparingTo("0.03")
        assertThat(performance["kokRate"].decimalValue()).isEqualByComparingTo("0.03")
        jdbc.update("UPDATE spot_counters SET impressions = 6, clicks = 1 WHERE advertisement_id = ?", id)
        scheduler.aggregate()
        assertThat(detail(id)["performance"]["clickRate"].decimalValue()).isEqualByComparingTo("16.7")
        assertThat(detail(id)["performance"]["dailyAverageImpressions"].asLong()).isEqualTo(1)
    }

    @Test
    fun `the days stop at the end or the stop and a spot that has not run shows nothing`() {
        val ended = spot(start = today.minusDays(5), end = today.minusDays(3))
        val stoppedEarly = spot(start = today.plusDays(2))
        val scheduled = spot(start = today.plusDays(2))
        val old = spot(start = null)
        val draft = draft()
        stop(stoppedEarly)
        scheduler.aggregate()

        val past = detail(ended)["performance"]
        assertThat(past["elapsedDays"].asLong()).isEqualTo(3)
        assertThat(past["lastDate"].asText()).isEqualTo(today.minusDays(3).toString())
        assertThat(past["dailyAverageImpressions"].asLong()).isZero()
        listOf("kokRate", "clickRate", "hiddenRate").forEach { assertThat(past[it].isNull).isTrue() }
        val never = detail(stoppedEarly)["performance"]
        assertThat(never["elapsedDays"].asLong()).isZero()
        assertThat(never["lastDate"].isNull).isTrue()
        assertThat(never["dailyAverageImpressions"].isNull).isTrue()
        val periodless = detail(old)["performance"]
        assertThat(periodless["elapsedDays"].isNull).isTrue()
        assertThat(periodless["impressions"].asLong()).isZero()
        listOf(scheduled, draft).forEach { id ->
            assertThat(detail(id)["performance"].isNull).isTrue()
            assertThat(row(id)["kokBunches"].isNull).isTrue()
            assertThat(row(id)["hiddenBunches"].isNull).isTrue()
        }
    }

    private fun spot(
        start: LocalDate? = today,
        end: LocalDate? = start?.plusDays(6),
        link: String? = null
    ): Long = jdbc.queryForObject(
        """INSERT INTO feed_advertisements (name, introduction, location_guide, photo_url, tags, external_link,
                place_provider, place_external_id, place_name, place_address, starts_at, ends_at, active)
            VALUES ('공방', '소개', '서울숲역', 'https://example.com/photo.jpg', '[]'::jsonb, ?, 'kakao',
                ?, '실제 공방', '서울 성동구', ?, ?, TRUE) RETURNING id""",
        Long::class.java,
        link,
        UUID.randomUUID().toString(),
        start?.let { Timestamp.from(SpotPeriod.startsAt(it)) },
        end?.let { Timestamp.from(SpotPeriod.endsAt(it)) }
    )!!

    private fun draft(): Long = jdbc.queryForObject(
        """INSERT INTO spot_drafts (id, name, tags, created_at, updated_at)
            VALUES (nextval(pg_get_serial_sequence('feed_advertisements', 'id')), '새 공방', '[]'::jsonb, now(), now())
            RETURNING id""",
        Long::class.java
    )!!

    private fun bunchOf(memberId: Long): Long = jdbc.queryForObject(
        "SELECT bunch_id FROM bunch_memberships WHERE member_id = ? AND status = 'ACTIVE'",
        Long::class.java,
        memberId
    )!!

    private fun counter(
        id: Long,
        column: String
    ): Long = jdbc.queryForObject(
        "SELECT $column FROM spot_counters WHERE advertisement_id = ?",
        Long::class.java,
        id
    )!!

    private fun record(
        id: Long,
        kind: String,
        bearer: String
    ): ResultActions =
        mvc.perform(post("/api/v1/feed/advertisements/$id/$kind").header(HttpHeaders.AUTHORIZATION, bearer))

    private fun stop(id: Long) {
        mvc.perform(post("/api/v1/admin/spots/$id/stop").cookie(adminCookie()))
            .andExpect(status().isOk)
    }

    private fun detail(id: Long): JsonNode = data("/api/v1/admin/spots/$id")

    private fun row(id: Long): JsonNode =
        data("/api/v1/admin/spots?size=100")["items"].single { it["id"].asLong() == id }

    private fun data(path: String): JsonNode {
        val response = mvc.perform(get(path).cookie(adminCookie()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andReturn().response
        return mapper.readTree(response.getContentAsString(Charsets.UTF_8))["data"]
    }

    private fun bearer(memberId: Long): String {
        val pair = tokens.generateToken(memberId, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(sessionId, memberId, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())
        ownSessions.add(sessionId to memberId)
        return "Bearer ${pair.accessToken}"
    }

    private fun adminCookie(): Cookie {
        adminToken?.let { return Cookie(AdminSessionCookie.NAME, it) }
        val account = accounts.saveAndFlush(
            AdminAccount(username = "admin-${UUID.randomUUID()}", passwordHash = "not-used")
        )
        val created = AdminTokens.generate()
        adminSessions.create(AdminTokens.hash(created), account.id)
        admin = account
        adminToken = created
        return Cookie(AdminSessionCookie.NAME, created)
    }
}
