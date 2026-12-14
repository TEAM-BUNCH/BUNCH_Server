package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.social.application.FeedAccessService
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.AdminTokens
import com.bunch.social.api.dto.CreateSocialCommentRequest
import com.bunch.social.api.dto.SocialContentReportRequest
import com.bunch.social.application.SocialCommentService
import com.bunch.social.application.SocialContentReportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminBundleReportActionIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var accounts: AdminAccountRepository

    @Autowired
    private lateinit var sessions: AdminSessionRedisRepository

    @Autowired
    private lateinit var contentReports: SocialContentReportService

    @Autowired
    private lateinit var comments: SocialCommentService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var access: FeedAccessService

    private var admin: AdminAccount? = null
    private var token: String? = null

    @AfterEach
    fun removeAdmin() {
        jdbc.update("DELETE FROM moderation_actions")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `a hidden bundle is seen by its bunch only until it is shown again`() {
        val scene = scene()
        report(scene)
        val number = number()

        act(number, "HIDE", "내부 메모").andExpect(status().isOk)

        assertThat(seenBy(scene.owner, scene)).isTrue()
        assertThat(seenBy(scene.mate, scene)).isTrue()
        assertThat(seenBy(scene.reporter, scene)).isFalse()
        assertThat(listedFor(scene.reporter, scene)).isEmpty()
        assertThat(listedFor(scene.mate, scene)).containsExactly(scene.bundle)
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { access.readPublishedBundle(scene.reporter, scene.bundle) }
        val detail = detail(number)
        assertThat(detail["status"].asText()).isEqualTo("ACTIONED")
        assertThat(detail["bundle"]["hidden"].asBoolean()).isTrue()
        assertThat(detail["actions"][0]["action"].asText()).isEqualTo("HIDE")
        assertThat(detail["actions"][0]["memo"].asText()).isEqualTo("내부 메모")
        act(number, "HIDE").expectError(ErrorCode.REPORT_STATE_CONFLICT)

        unhide(number).andExpect(status().isOk)

        assertThat(seenBy(scene.reporter, scene)).isTrue()
        assertThat(detail(number)["status"].asText()).isEqualTo("ACTIONED")
        assertThat(detail(number)["actions"].map { it["action"].asText() }).containsExactly("UNHIDE", "HIDE")
        unhide(number).expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    @Test
    fun `a new report of a hidden bundle brings it back to the received ones`() {
        val scene = scene()
        report(scene)
        act(number(), "HIDE").andExpect(status().isOk)

        // Its bunch still sees it and can report it (9.3.3 logic 4).
        contentReports.bundle(scene.mate, scene.bundle, reason())

        val number = number()
        // Opening the detail starts the review of the new report.
        assertThat(detail(number)["status"].asText()).isEqualTo("REVIEWING")
        assertThat(detail(number)["unhandledCount"].asInt()).isEqualTo(1)
        act(number, "DISMISS").andExpect(status().isOk)
        assertThat(detail(number)["bundle"]["hidden"].asBoolean()).isTrue()
    }

    @Test
    fun `deleting removes the bundle with its comments and keeps the reports`() {
        val scene = scene()
        comments.create(scene.owner, scene.bundle, UUID.randomUUID(), CreateSocialCommentRequest("댓글", null))
        report(scene, BunchReportReason.HARASSMENT)
        report(scene, BunchReportReason.HARASSMENT)
        val number = number()

        act(number, "DELETE").andExpect(status().isOk)

        assertThat(bundles.findById(scene.bundle)).isEmpty
        assertThat(count("social_comments")).isZero()
        assertThat(count("social_content_reports")).isEqualTo(2)
        val detail = detail(number)
        assertThat(detail["deleted"].asBoolean()).isTrue()
        assertThat(detail["status"].asText()).isEqualTo("ACTIONED")
        assertThat(detail["bundle"]["title"].asText()).isEqualTo("신고 대상")
        assertThat(detail["actions"][0]["action"].asText()).isEqualTo("DELETE")
        assertThat(detail["actions"][0]["reason"].asText()).isEqualTo("HARASSMENT")
        act(number, "DISMISS").expectError(ErrorCode.REPORT_STATE_CONFLICT)
        unhide(number).expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    @Test
    fun `dismissing leaves the bundle as it is`() {
        val scene = scene()
        report(scene)
        val number = number()

        act(number, "DISMISS").andExpect(status().isOk)

        assertThat(seenBy(scene.reporter, scene)).isTrue()
        assertThat(detail(number)["status"].asText()).isEqualTo("DISMISSED")
        assertThat(detail(number)["bundle"]["hidden"].asBoolean()).isFalse()
        act(number, "DELETE").expectError(ErrorCode.REPORT_STATE_CONFLICT)
    }

    private data class Scene(
        val owner: Long,
        val mate: Long,
        val bunch: Long,
        val bundle: Long,
        val reporter: Long
    )

    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val mate = member()
        join(mate, issue(owner, bunch))
        val now = Instant.now()
        val bundle = bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = "신고 대상",
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        ).id
        val reporter = member()
        publicBunch(reporter)

        return Scene(owner, mate, bunch, bundle, reporter)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun seenBy(
        member: Long,
        scene: Scene
    ): Boolean = scene.bundle in access.visibleBundleIds(member, listOf(scene.bundle), forFeed = false)

    private fun listedFor(
        member: Long,
        scene: Scene
    ): List<Long> = access.publishedBundles(member, scene.bunch, PageRequest.of(0, 10)).content.map { it.id }

    private fun report(
        scene: Scene,
        reason: BunchReportReason = BunchReportReason.SPAM
    ) = contentReports.bundle(scene.reporter, scene.bundle, reason(reason))

    private fun reason(reason: BunchReportReason = BunchReportReason.SPAM) = SocialContentReportRequest(reason, null)

    private fun number(): Long = read("/api/v1/admin/reports")["items"].single()["reportNo"].asLong()

    private fun detail(number: Long): JsonNode = read("/api/v1/admin/reports/$number")

    private fun act(
        number: Long,
        action: String,
        memo: String? = null
    ): ResultActions = mvc.perform(
        post("/api/v1/admin/reports/$number/actions")
            .cookie(adminCookie())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("action" to action, "memo" to memo)))
    )

    private fun unhide(number: Long): ResultActions = mvc.perform(
        post("/api/v1/admin/reports/$number/unhide").cookie(adminCookie())
    )

    private fun ResultActions.expectError(error: ErrorCode) {
        andExpect(status().`is`(error.status)).andExpect(jsonPath("$.error.code").value(error.code))
    }

    private fun read(path: String): JsonNode {
        val response = mvc.perform(get(path).cookie(adminCookie()))
            .andExpect(status().isOk)
            .andReturn()
            .response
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
}
