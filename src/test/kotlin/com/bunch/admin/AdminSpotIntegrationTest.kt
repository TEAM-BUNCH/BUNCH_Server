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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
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
class AdminSpotIntegrationTest : BunchIntegrationSupport() {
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
    fun signUrls() {
        Mockito.`when`(objects.sign(Mockito.anyString())).thenAnswer { "https://signed.test/${it.arguments[0]}" }
    }

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM spot_drafts")
        jdbc.update("DELETE FROM feed_advertisements")
        jdbc.update("DELETE FROM image_assets WHERE object_key LIKE 'spots/%'")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `a registered spot is shown to the members from its first day`() {
        val spot = created(form(), photo())

        assertThat(spot["status"].asText()).isEqualTo("LIVE")
        assertThat(spot["startDate"].asText()).isEqualTo(today.toString())
        assertThat(spot["endDate"].asText()).isEqualTo(today.plusDays(13).toString())
        assertThat(spot["photoUrl"].asText()).startsWith("https://signed.test/spots/")
        assertThat(spot["tags"].map { it.asText() }).containsExactly("예약 가능", "4인")
        val shown = advertisements.read(member(), spot.id())
        assertThat(shown.locationGuide).isEqualTo("서울숲역 도보 7분")
        assertThat(shown.photoUrl).isEqualTo(spot["photoUrl"].asText())
        assertThat(shown.place.externalId).isEqualTo("studio-1")
        assertThat(read(spot.id())).isEqualTo(spot)
        // The last day is shown through its end, in Korean time.
        assertThat(endsAt(spot.id())).isEqualTo(SpotPeriod.startsAt(today.plusDays(14)))
    }

    @Test
    fun `a spot is not registered without what is required or with what breaks a limit`() {
        listOf(
            form("name" to null),
            form("name" to "   "),
            form("name" to "가".repeat(16)),
            form("introduction" to null),
            form("introduction" to "가".repeat(21)),
            form("tags" to listOf("a", "b", "c", "d", "e")),
            form("tags" to listOf("a", " a ")),
            form("tags" to listOf("가".repeat(11))),
            form("tags" to listOf(" ")),
            form("place" to null),
            form("place" to mapOf("provider" to "KA KAO", "externalId" to "1", "name" to "장소")),
            form("locationGuide" to null),
            form("locationGuide" to "가".repeat(26)),
            form("externalLink" to "http://example.com"),
            form("externalLink" to "example.com"),
            form("startDate" to null),
            form("endDate" to null),
            form("startDate" to today.minusDays(1).toString()),
            form("endDate" to today.minusDays(1).toString())
        ).forEach { create(it, photo()).andExpect(status().isBadRequest) }
        create(form(), null).andExpect(status().isBadRequest)
        create(form(), file("not an image".toByteArray())).andExpect(status().isBadRequest)

        assertThat(count("feed_advertisements")).isZero()
        assertThat(count("spot_drafts")).isZero()
        assertThat(uploads()).isZero()
        // The limits themselves are allowed, and the link is not required.
        create(
            form(
                "name" to "가".repeat(15),
                "introduction" to "가".repeat(20),
                "tags" to listOf("가".repeat(10), "b", "c", "d"),
                "locationGuide" to "가".repeat(25),
                "externalLink" to null,
                "endDate" to today.toString()
            ),
            photo()
        ).andExpect(status().isOk)
    }

    @Test
    fun `a draft keeps what was written until it is registered under the same id`() {
        create(mapOf("mode" to "DRAFT"), null).andExpect(status().isBadRequest)
        val draft = created(mapOf("mode" to "DRAFT", "name" to "플로디", "externalLink" to "http"), null)
        val id = draft.id()
        val viewer = member()

        assertThat(draft["status"].asText()).isEqualTo("DRAFT")
        assertThat(draft["photoUrl"].isNull).isTrue()
        assertThat(count("feed_advertisements")).isZero()
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(viewer, id) }

        val withPhoto = updated(id, mapOf("mode" to "DRAFT"), photo())
        assertThat(withPhoto["photoUrl"].asText()).startsWith("https://signed.test/spots/")
        assertThat(withPhoto["name"].isNull).isTrue()
        // The saved photo stays until it is taken away.
        assertThat(updated(id, mapOf("mode" to "DRAFT", "name" to "플로디"), null)["photoUrl"].isNull).isFalse()
        val without = updated(id, mapOf("mode" to "DRAFT", "name" to "플로디", "removePhoto" to true), null)
        assertThat(without["photoUrl"].isNull).isTrue()
        assertThat(spotAssets()).isZero()
        assertThat(deletions()).isEqualTo(1)

        update(id, form(), null).andExpect(status().isBadRequest)
        update(id, form("startDate" to today.minusDays(1).toString()), photo()).andExpect(status().isBadRequest)
        val tomorrow = today.plusDays(1).toString()
        val registered = updated(id, form("startDate" to tomorrow), photo())

        assertThat(registered.id()).isEqualTo(id)
        assertThat(registered["status"].asText()).isEqualTo("SCHEDULED")
        assertThat(count("spot_drafts")).isZero()
        assertThat(spotAssets()).isEqualTo(1)
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(viewer, id) }
        assertThat(advertisements.selectForFeed(viewer, 6, listOf(6), null).placements).isEmpty()
        // A spot that comes next gets another id.
        assertThat(created(form(), photo()).id()).isGreaterThan(id)
    }

    @Test
    fun `an edit of a live spot keeps its first day and is written in the history`() {
        val id = created(form(), photo()).id()
        val firstKey = photoKey(id)

        update(id, form("startDate" to today.plusDays(1).toString()), null).andExpect(status().isBadRequest)
        update(id, form("mode" to "DRAFT"), null).andExpect(status().isBadRequest)
        update(id, form("removePhoto" to true), null).andExpect(status().isBadRequest)
        update(id, form("locationGuide" to null), null).andExpect(status().isBadRequest)
        updated(id, form(), null)
        assertThat(changes(id)).isEmpty()

        val edited = updated(id, form("introduction" to "여기서 뭉쳐봐요!", "externalLink" to null), photo())

        assertThat(edited["introduction"].asText()).isEqualTo("여기서 뭉쳐봐요!")
        assertThat(changes(id)).containsExactly(
            "대표 사진 변경",
            "한 줄 소개 ‘도자기 원데이 클래스’ → ‘여기서 뭉쳐봐요!’",
            "연결 링크 ‘https://example.com’ → 없음"
        )
        assertThat(photoKey(id)).isNotEqualTo(firstKey)
        assertThat(spotAssets()).isEqualTo(1)
        Mockito.verify(objects).deleteImage(firstKey)
    }

    @Test
    fun `a spot is shown only within its period and one that was stopped stays ended`() {
        val id = created(form(), photo()).id()
        val viewer = member()
        jdbc.update(
            """UPDATE feed_advertisements SET starts_at = now() - interval '3 days',
                ends_at = now() - interval '1 day' WHERE id = ?""",
            id
        )

        assertThat(read(id)["status"].asText()).isEqualTo("ENDED")
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(viewer, id) }
        assertThat(advertisements.selectForFeed(viewer, 6, listOf(6), null).placements).isEmpty()

        jdbc.update("UPDATE feed_advertisements SET active = false, ends_at = NULL WHERE id = ?", id)
        val start = read(id)["startDate"].asText()
        val edited = updated(id, form("name" to "새 이름", "startDate" to start), null)

        assertThat(edited["status"].asText()).isEqualTo("ENDED")
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(viewer, id) }
    }

    @Test
    fun `an advertisement made before periods stays shown until it is given one`() {
        val id = jdbc.queryForObject(
            """INSERT INTO feed_advertisements
                (name, introduction, photo_url, place_provider, place_external_id, place_name)
                VALUES ('공방', '소개', 'https://example.com/photo.jpg', 'kakao', 'old', '실제 공방') RETURNING id""",
            Long::class.java
        )!!
        val viewer = member()

        val before = read(id)
        assertThat(before["status"].asText()).isEqualTo("LIVE")
        assertThat(before["startDate"].isNull).isTrue()
        assertThat(advertisements.read(viewer, id).photoUrl).isEqualTo("https://example.com/photo.jpg")
        assertThat(advertisements.read(viewer, id).locationGuide).isNull()

        val edited = updated(id, form(), null)

        assertThat(edited["photoUrl"].asText()).isEqualTo("https://example.com/photo.jpg")
        assertThat(edited["endDate"].asText()).isEqualTo(today.plusDays(13).toString())
        assertThat(advertisements.read(viewer, id).locationGuide).isEqualTo("서울숲역 도보 7분")
    }

    @Test
    fun `only an administrator writes spots and one that is not there is not found`() {
        mvc.perform(multipart("/api/v1/admin/spots").file(part(form())).file(photo()))
            .andExpect(status().isUnauthorized)
        mvc.perform(get("/api/v1/admin/spots/1")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/v1/admin/spots/999999999").cookie(adminCookie()))
            .andExpect(status().isNotFound)
        update(999999999, form(), photo()).andExpect(status().isNotFound)
        assertThat(uploads()).isZero()
    }

    private fun form(vararg changes: Pair<String, Any?>): Map<String, Any?> = mapOf(
        "mode" to "REGISTER",
        "name" to "플로디스튜디오",
        "introduction" to "도자기 원데이 클래스",
        "tags" to listOf("예약 가능", "4인"),
        "locationGuide" to "서울숲역 도보 7분",
        "externalLink" to "https://example.com",
        "place" to mapOf("provider" to "kakao", "externalId" to "studio-1", "name" to "플로디", "address" to "서울"),
        "startDate" to today.toString(),
        "endDate" to today.plusDays(13).toString()
    ) + changes

    private fun part(form: Map<String, Any?>) =
        MockMultipartFile("spot", "", "application/json", mapper.writeValueAsBytes(form))

    private fun photo(): MockMultipartFile {
        val output = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(40, 50, BufferedImage.TYPE_INT_RGB), "png", output)
        return file(output.toByteArray())
    }

    private fun file(bytes: ByteArray) = MockMultipartFile("photo", "spot.png", "image/png", bytes)

    private fun create(
        form: Map<String, Any?>,
        photo: MockMultipartFile?
    ): ResultActions = send(HttpMethod.POST, "/api/v1/admin/spots", form, photo)

    private fun update(
        id: Long,
        form: Map<String, Any?>,
        photo: MockMultipartFile?
    ): ResultActions = send(HttpMethod.PUT, "/api/v1/admin/spots/$id", form, photo)

    private fun send(
        method: HttpMethod,
        path: String,
        form: Map<String, Any?>,
        photo: MockMultipartFile?
    ): ResultActions {
        val request = multipart(method, path).file(part(form))
        photo?.let { request.file(it) }
        return mvc.perform(request.cookie(adminCookie()))
    }

    private fun created(
        form: Map<String, Any?>,
        photo: MockMultipartFile?
    ): JsonNode = data(create(form, photo))

    private fun updated(
        id: Long,
        form: Map<String, Any?>,
        photo: MockMultipartFile?
    ): JsonNode = data(update(id, form, photo))

    private fun read(id: Long): JsonNode =
        data(mvc.perform(get("/api/v1/admin/spots/$id").cookie(adminCookie())))

    private fun data(result: ResultActions): JsonNode {
        val response = result.andExpect(status().isOk).andReturn().response
        return mapper.readTree(response.getContentAsString(Charsets.UTF_8))["data"]
    }

    private fun JsonNode.id(): Long = this["id"].asLong()

    private fun endsAt(id: Long): Instant = jdbc.queryForObject(
        "SELECT ends_at FROM feed_advertisements WHERE id = ?",
        java.sql.Timestamp::class.java,
        id
    )!!.toInstant()

    private fun photoKey(id: Long): String = jdbc.queryForObject(
        """SELECT a.object_key FROM feed_advertisements s JOIN image_assets a ON a.id = s.photo_asset_id
            WHERE s.id = ?""",
        String::class.java,
        id
    )!!

    private fun changes(id: Long): List<String> = jdbc.queryForList(
        "SELECT content FROM spot_changes WHERE spot_id = ? ORDER BY id",
        String::class.java,
        id
    )

    private fun spotAssets(): Long = jdbc.queryForObject(
        "SELECT count(*) FROM image_assets WHERE object_key LIKE 'spots/%'",
        Long::class.java
    )!!

    private fun uploads(): Int = calls("put")

    private fun deletions(): Int = calls("delete") + calls("deleteImage")

    private fun calls(name: String): Int =
        Mockito.mockingDetails(objects).invocations.count { it.method.name == name }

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
}
