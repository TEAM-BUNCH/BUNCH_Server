package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.feed.domain.SpotPeriod
import com.bunch.feed.application.AdvertisementService
import com.bunch.global.exception.ErrorCode
import com.bunch.global.image.R2ObjectStorage
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.imageio.ImageIO

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminSpotManagementIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var accounts: AdminAccountRepository

    @Autowired
    private lateinit var sessions: AdminSessionRedisRepository

    @Autowired
    private lateinit var advertisements: AdvertisementService

    @MockitoBean
    private lateinit var objects: R2ObjectStorage

    private var admin: AdminAccount? = null
    private var token: String? = null
    private val today: LocalDate get() = SpotPeriod.today(Instant.now())

    @BeforeEach
    fun prepare() {
        jdbc.update("DELETE FROM spot_drafts")
        jdbc.update("DELETE FROM feed_advertisements")
        Mockito.`when`(objects.sign(Mockito.anyString())).thenAnswer { "https://signed.test/${it.arguments[0]}" }
    }

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM pinned_places")
        jdbc.update("DELETE FROM spot_drafts")
        jdbc.update("DELETE FROM feed_advertisements")
        jdbc.update("DELETE FROM image_assets WHERE object_key LIKE 'spots/%'")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `the tabs divide the spots by their state and count them`() {
        val scene = scene()

        val all = list("")

        assertThat(all.ids()).containsExactly(scene.draft, scene.ended, scene.scheduled, scene.live)
        assertThat(all["totalCount"].asLong()).isEqualTo(4)
        assertThat(all["page"].asInt()).isEqualTo(1)
        assertThat(all["size"].asInt()).isEqualTo(20)
        mapOf("LIVE" to scene.live, "SCHEDULED" to scene.scheduled, "DRAFT" to scene.draft, "ENDED" to scene.ended)
            .forEach { (tab, id) ->
                val tabbed = list("?status=$tab")
                assertThat(tabbed.ids()).containsExactly(id)
                assertThat(tabbed["items"][0]["status"].asText()).isEqualTo(tab)
                assertThat(tabbed["totalCount"].asLong()).isEqualTo(1)
                assertThat(tabbed["tabCounts"]).isEqualTo(all["tabCounts"])
            }
        assertThat(all["tabCounts"].map { it.asLong() }).containsExactly(4, 1, 1, 1, 1)
        val live = list("?status=LIVE")["items"][0]
        assertThat(live["name"].asText()).isEqualTo("플로디")
        assertThat(live["locationGuide"].asText()).isEqualTo("서울숲역 도보 7분")
        assertThat(live["photoUrl"].asText()).startsWith("https://signed.test/spots/")
        assertThat(live["startDate"].asText()).isEqualTo(today.toString())
        assertThat(live["endDate"].asText()).isEqualTo(today.plusDays(6).toString())
        val draft = list("?status=DRAFT")["items"][0]
        listOf("introduction", "photoUrl", "locationGuide", "startDate", "endDate").forEach {
            assertThat(draft[it].isNull).describedAs(it).isTrue()
        }
    }

    @Test
    fun `the search looks in the name, the location guide or both within the tab`() {
        val scene = scene()

        assertThat(list("?query=공방").ids()).containsExactly(scene.draft, scene.scheduled)
        assertThat(list("?query=성수").ids()).containsExactly(scene.ended, scene.scheduled)
        assertThat(list("?query=성수&searchField=NAME").ids()).containsExactly(scene.ended)
        assertThat(list("?query=성수&searchField=LOCATION_GUIDE").ids()).containsExactly(scene.scheduled)
        assertThat(list("?query=성수&status=SCHEDULED").ids()).containsExactly(scene.scheduled)
        val none = list("?query=없는말")
        assertThat(none.ids()).isEmpty()
        assertThat(none["totalCount"].asLong()).isZero()
        assertThat(none["tabCounts"]["all"].asLong()).isEqualTo(4)
        // What means something in a pattern is searched as it is.
        assertThat(list("?query=%25").ids()).isEmpty()
        assertThat(list("?query=_").ids()).isEmpty()
    }

    @Test
    fun `the list is ordered and paged, and a wrong condition is refused`() {
        val scene = scene()

        assertThat(list("?sort=OLDEST").ids()).containsExactly(scene.live, scene.scheduled, scene.ended, scene.draft)
        val second = list("?size=3&page=2")
        assertThat(second.ids()).containsExactly(scene.live)
        assertThat(second["totalCount"].asLong()).isEqualTo(4)
        listOf("?page=0", "?size=0", "?size=101", "?status=STOPPED", "?searchField=PLACE", "?query=${"a".repeat(51)}")
            .forEach { fetch("/api/v1/admin/spots$it").andExpect(status().isBadRequest) }
        mvc.perform(get("/api/v1/admin/spots")).andExpect(status().isUnauthorized)
    }

    @Test
    fun `a stopped spot leaves the feed, stays ended and keeps the places that were kok-ed`() {
        val id = register("플로디", today)
        val viewer = member()
        create(viewer)
        advertisements.pin(viewer, id)
        val pins = count("pinned_places")

        stop(id).andExpect(status().isOk)

        assertThat(list("?status=ENDED").ids()).containsExactly(id)
        assertThat(detail(id)["status"].asText()).isEqualTo("ENDED")
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(viewer, id) }
        assertThat(advertisements.selectForFeed(viewer, 6, listOf(6), null).placements).isEmpty()
        assertThat(count("pinned_places")).isEqualTo(pins)
        assertThat(
            jdbc.queryForObject(
                "SELECT stopped_at IS NOT NULL FROM feed_advertisements WHERE id = ?",
                Boolean::class.java,
                id
            )
        ).isTrue()
        // Only an edit is written in the history, and an edit does not show a stopped spot again.
        assertThat(detail(id)["changes"].toList()).isEmpty()
        update(id, form("플로디", today, "endDate" to today.plusDays(30).toString())).andExpect(status().isOk)
        assertThat(detail(id)["status"].asText()).isEqualTo("ENDED")
        stop(id).expectConflict()
    }

    @Test
    fun `a spot that is to come can be stopped, an ended or saved one cannot`() {
        val scene = scene()

        stop(scene.ended).expectConflict()
        stop(scene.draft).expectConflict()
        stop(scene.scheduled).andExpect(status().isOk)
        assertThat(detail(scene.scheduled)["status"].asText()).isEqualTo("ENDED")
        stop(999999999).andExpect(status().isNotFound)
        mvc.perform(post("/api/v1/admin/spots/${scene.live}/stop")).andExpect(status().isUnauthorized)
        assertThat(detail(scene.live)["status"].asText()).isEqualTo("LIVE")
    }

    @Test
    fun `the detail shows what was edited, the latest first`() {
        val id = register("플로디", today)
        assertThat(detail(id)["changes"].toList()).isEmpty()

        update(id, form("플로디", today, "introduction" to "첫 수정")).andExpect(status().isOk)
        update(id, form("새 이름", today, "introduction" to "첫 수정")).andExpect(status().isOk)

        val changes = detail(id)["changes"]
        assertThat(changes.map { it["content"].asText() })
            .containsExactly("장소명 ‘플로디’ → ‘새 이름’", "한 줄 소개 ‘도자기 클래스’ → ‘첫 수정’")
        assertThat(changes.map { it["type"].asText() }).containsOnly("EDIT")
        assertThat(Instant.parse(changes[0]["changedAt"].asText()))
            .isAfter(Instant.parse(changes[1]["changedAt"].asText()))
    }

    // One spot of each state, made in this order.
    private fun scene(): Scene {
        val live = register("플로디", today)
        val scheduled = register("도자기 공방", today.plusDays(3), "locationGuide" to "성수역 앞")
        val ended = register("성수 카페", today)
        jdbc.update(
            """UPDATE feed_advertisements SET starts_at = now() - interval '9 days',
                ends_at = now() - interval '1 day' WHERE id = ?""",
            ended
        )
        val draft = id(send(multipart("/api/v1/admin/spots").file(part(mapOf("mode" to "DRAFT", "name" to "새 공방")))))
        return Scene(live, scheduled, ended, draft)
    }

    private fun register(
        name: String,
        start: LocalDate,
        vararg changes: Pair<String, Any?>
    ): Long = id(send(multipart("/api/v1/admin/spots").file(part(form(name, start, *changes))).file(photo())))

    private fun update(
        id: Long,
        form: Map<String, Any?>
    ): ResultActions = send(multipart(HttpMethod.PUT, "/api/v1/admin/spots/$id").file(part(form)))

    private fun form(
        name: String,
        start: LocalDate,
        vararg changes: Pair<String, Any?>
    ): Map<String, Any?> = mapOf(
        "mode" to "REGISTER",
        "name" to name,
        "introduction" to "도자기 클래스",
        "locationGuide" to "서울숲역 도보 7분",
        "place" to mapOf("provider" to "kakao", "externalId" to "studio-1", "name" to "플로디", "address" to "서울"),
        "startDate" to start.toString(),
        "endDate" to start.plusDays(6).toString()
    ) + changes

    private fun part(form: Map<String, Any?>) =
        MockMultipartFile("spot", "", "application/json", mapper.writeValueAsBytes(form))

    private fun photo(): MockMultipartFile {
        val output = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(40, 50, BufferedImage.TYPE_INT_RGB), "png", output)
        return MockMultipartFile("photo", "spot.png", "image/png", output.toByteArray())
    }

    private fun send(request: MockMultipartHttpServletRequestBuilder) =
        mvc.perform(request.cookie(adminCookie()))

    private fun fetch(path: String): ResultActions =
        mvc.perform(get(path).cookie(adminCookie()))

    private fun stop(id: Long): ResultActions =
        mvc.perform(post("/api/v1/admin/spots/$id/stop").cookie(adminCookie()))

    private fun ResultActions.expectConflict() {
        andExpect(status().isConflict).andExpect(jsonPath("$.error.code").value("ADMIN_003"))
    }

    private fun list(query: String): JsonNode = data(fetch("/api/v1/admin/spots$query"))

    private fun detail(id: Long): JsonNode = data(fetch("/api/v1/admin/spots/$id"))

    private fun id(result: ResultActions): Long = data(result)["id"].asLong()

    private fun JsonNode.ids(): List<Long> = this["items"].map { it["id"].asLong() }

    private fun data(result: ResultActions): JsonNode {
        val response = result.andExpect(status().isOk).andReturn().response
        return mapper.readTree(response.getContentAsString(Charsets.UTF_8))["data"]
    }

    private fun adminCookie(): Cookie {
        token?.let { return Cookie(AdminSessionCookie.NAME, it) }
        val account = accounts.saveAndFlush(
            AdminAccount(username = "admin-${UUID.randomUUID()}", passwordHash = "not-used")
        )
        val created = AdminTokens.generate()
        sessions.create(AdminTokens.hash(created), account.id)
        admin = account
        token = created
        return Cookie(AdminSessionCookie.NAME, created)
    }

    private data class Scene(
        val live: Long,
        val scheduled: Long,
        val ended: Long,
        val draft: Long
    )
}
