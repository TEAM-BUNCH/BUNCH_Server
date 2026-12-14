package com.bunch.admin

import com.bunch.admin.domain.AdminAccount
import com.bunch.admin.domain.AdminAccountRepository
import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.social.domain.BunchReportReason
import com.bunch.bunch.domain.Visibility
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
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
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminAccumulationIntegrationTest : BunchIntegrationSupport() {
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

    private var admin: AdminAccount? = null
    private var token: String? = null

    @AfterEach
    fun removeOwnData() {
        jdbc.update("DELETE FROM moderation_actions")
        jdbc.update("DELETE FROM bunch_suspensions")
        jdbc.update("DELETE FROM member_suspensions")
        token?.let { sessions.delete(AdminTokens.hash(it)) }
        admin?.let(accounts::delete)
    }

    @Test
    fun `the bundles an administrator hid or deleted are counted for the bunch and shown from three`() {
        val scene = scene()

        act(scene.report(0), "HIDE", "첫 메모")
        act(scene.report(1), "HIDE", null)
        // Two are not yet shown, but the bunch is told how often it was suspended.
        assertThat(detail(scene.report(1))["accumulation"].isNull).isTrue()
        assertThat(detail(scene.report(1))["suspensionCount"].asInt()).isZero()

        act(scene.report(2), "DELETE", "삭제 메모")
        // A bundle that was hidden and shown again is not counted.
        act(scene.report(3), "HIDE", null)
        unhide(scene.report(3))

        val three = detail(scene.report(2))["accumulation"]
        assertThat(three["count"].asInt()).isEqualTo(3)
        assertThat(three["threshold"].asInt()).isEqualTo(3)
        assertThat(three["moreCount"].asInt()).isZero()
        assertThat(three["recent"].map { it["title"].asText() }).containsExactly("번들 2", "번들 1", "번들 0")
        assertThat(three["recent"].map { it["action"].asText() }).containsExactly("DELETE", "HIDE", "HIDE")
        assertThat(three["recent"][0]["memo"].asText()).isEqualTo("삭제 메모")
        assertThat(three["recent"][0]["type"].asText()).isEqualTo("BUNDLE")

        // The fourth is counted, and only the latest three are listed.
        act(scene.report(4), "HIDE", null)
        val four = detail(scene.report(4))["accumulation"]
        assertThat(four["count"].asInt()).isEqualTo(4)
        assertThat(four["recent"]).hasSize(3)
        assertThat(four["moreCount"].asInt()).isEqualTo(1)
    }

    @Test
    fun `only the latest 90 days count and a count starts again when a suspension ends`() {
        val scene = scene()
        listOf(0, 1, 2).forEach { act(scene.report(it), "HIDE", null) }
        assertThat(detail(scene.report(0))["accumulation"]["count"].asInt()).isEqualTo(3)

        doneAgo(scene.bundles[0], 100)
        assertThat(detail(scene.report(0))["accumulation"].isNull).isTrue()

        // What was handled before the last suspension ended is not counted, also within the 90 days.
        listOf(0, 1, 2).forEach { doneAgo(scene.bundles[it], 10) }
        assertThat(detail(scene.report(0))["accumulation"]["count"].asInt()).isEqualTo(3)
        bunchSuspension(scene.bunch, "DAYS_30", startedDaysAgo = 20, endsDaysAgo = -5, releasedDaysAgo = 5)
        assertThat(detail(scene.report(0))["accumulation"].isNull).isTrue()
        assertThat(detail(scene.report(0))["suspensionCount"].asInt()).isEqualTo(1)

        // And what is handled after it is counted from zero.
        act(scene.report(3), "HIDE", null)
        assertThat(detail(scene.report(3))["accumulation"].isNull).isTrue()
    }

    @Test
    fun `nothing is shown of a bunch that is suspended now and the suspensions that were are counted`() {
        val scene = scene()
        listOf(0, 1, 2).forEach { act(scene.report(it), "HIDE", null) }
        bunchSuspension(scene.bunch, "DAYS_7", startedDaysAgo = 400, endsDaysAgo = 393, releasedDaysAgo = 395)
        bunchSuspension(scene.bunch, "DAYS_7", startedDaysAgo = 300, endsDaysAgo = 293)
        assertThat(detail(scene.report(0))["suspensionCount"].asInt()).isEqualTo(2)

        // The suspension whose time was up is closed when a new one is made.
        jdbc.update("UPDATE bunch_suspensions SET released_at = ? WHERE released_at IS NULL", daysAgo(293))
        bunchSuspension(scene.bunch, "PERMANENT", startedDaysAgo = 1, endsDaysAgo = null)

        val suspended = detail(scene.report(0))
        assertThat(suspended["accumulation"].isNull).isTrue()
        assertThat(suspended["suspensionCount"].isNull).isTrue()
    }

    @Test
    fun `the comments a writer wrote that were hidden or deleted are counted for the writer`() {
        val scene = scene()
        val writer = member()
        publicBunch(writer)
        val first = write(writer, scene.bundles[0], "첫 댓글")
        val reply = write(writer, scene.bundles[0], "답글이에요", first)
        val third = write(writer, scene.bundles[0], "세 번째")
        val numbers = listOf(first, reply, third).map {
            contentReports.comment(scene.reporter, scene.bundles[0], it, reason())
            commentReportNo(it)
        }
        act(numbers[0], "HIDE", null)
        act(numbers[1], "HIDE", null)
        assertThat(detail(numbers[1])["accumulation"].isNull).isTrue()

        act(numbers[2], "DELETE", "메모")

        val shown = detail(numbers[2])
        assertThat(shown["accumulation"]["count"].asInt()).isEqualTo(3)
        val entries = shown["accumulation"]["recent"]
        assertThat(entries.map { it["type"].asText() }).containsExactly("COMMENT", "REPLY", "COMMENT")
        assertThat(entries.map { it["text"].asText() }).containsExactly("세 번째", "답글이에요", "첫 댓글")
        assertThat(shown["suspensionCount"].asInt()).isZero()
        assertThat(shown["accumulation"]["selfDeletedCount"].asInt()).isZero()

        // A reported comment the writer deleted is told of beside the count, which it is not part of.
        jdbc.update(
            "INSERT INTO moderation_actions (action, target_kind, target_id, target_member_id, created_at, " +
                "self_deleted) VALUES ('AUTHOR_DELETED', 'COMMENT', ?, ?, ?, TRUE)",
            Long.MAX_VALUE,
            writer,
            daysAgo(1)
        )
        val after = detail(numbers[2])["accumulation"]
        assertThat(after["count"].asInt()).isEqualTo(3)
        assertThat(after["selfDeletedCount"].asInt()).isEqualTo(1)

        // A writer who withdrew has none, and a writer who is suspended now has none shown.
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", writer)
        assertThat(detail(numbers[2])["accumulation"].isNull).isTrue()
        assertThat(detail(numbers[2])["suspensionCount"].isNull).isTrue()
        jdbc.update("UPDATE members SET account_status = 'ACTIVE' WHERE id = ?", writer)
        jdbc.update(
            "INSERT INTO member_suspensions (member_id, period, started_at, ends_at) " +
                "VALUES (?, 'PERMANENT', now(), NULL)",
            writer
        )
        assertThat(detail(numbers[2])["accumulation"].isNull).isTrue()
        assertThat(detail(numbers[2])["suspensionCount"].isNull).isTrue()
    }

    @Test
    fun `nothing is shown of a report that was closed by its writer`() {
        val scene = scene()
        listOf(0, 1, 2).forEach { act(scene.report(it), "HIDE", null) }
        jdbc.update(
            "INSERT INTO moderation_actions (action, target_kind, target_id, created_at) " +
                "VALUES ('AUTHOR_DELETED', 'BUNDLE', ?, now() + interval '1 second')",
            scene.bundles[2]
        )

        val closed = detail(scene.report(2))
        assertThat(closed["accumulation"].isNull).isTrue()
        assertThat(closed["suspensionCount"].isNull).isTrue()
    }

    @Test
    fun `a bundle report tells its bunch and what the bunch deleted by itself after a report`() {
        val scene = scene()
        listOf(0, 1, 2).forEach { act(scene.report(it), "HIDE", null) }
        val number = scene.report(0)

        assertThat(detail(number)["bundle"]["bunchId"].asLong()).isEqualTo(scene.bunch)
        assertThat(detail(number)["accumulation"]["selfDeletedCount"].asInt()).isZero()

        selfDeleted(scene.bundles[3], daysAgo = 1)
        // What was deleted before the range of the count is left out of both.
        selfDeleted(scene.bundles[4], daysAgo = 100)

        val shown = detail(number)["accumulation"]
        assertThat(shown["count"].asInt()).isEqualTo(3)
        assertThat(shown["selfDeletedCount"].asInt()).isEqualTo(1)
    }

    @Test
    fun `the reports of a bunch that was never suspended are read with the head of the list`() {
        val scene = scene()
        act(scene.report(0), "HIDE", null)

        val read = adminGet("/api/v1/admin/bunches/${scene.bunch}/reports").andExpect(status().isOk)
        val data = mapper.readTree(read.andReturn().response.getContentAsString(Charsets.UTF_8))["data"]

        assertThat(data["items"]).isNotEmpty()
        assertThat(data["bunch"]["bunchId"].asLong()).isEqualTo(scene.bunch)
        assertThat(data["bunch"]["name"].asText()).isNotBlank()
        assertThat(data["bunch"]["status"].asText()).isEqualTo("NORMAL")
        assertThat(data["bunch"]["deleted"].asBoolean()).isFalse()
        assertThat(data["bunch"]["memberCount"].asInt()).isEqualTo(1)
        // The detail of it is still only for those that were suspended, and a bunch nothing is known of is not found.
        adminGet("/api/v1/admin/bunches/${scene.bunch}").andExpect(status().isNotFound)
        adminGet("/api/v1/admin/bunches/${Long.MAX_VALUE}/reports").andExpect(status().isNotFound)
    }

    private fun adminGet(path: String): ResultActions =
        mvc.perform(get(path).cookie(adminCookie()))

    // A reported bundle its bunch deleted, as the system notes it [daysAgo] days ago.
    private fun selfDeleted(
        bundleId: Long,
        daysAgo: Int
    ) {
        jdbc.update(
            "INSERT INTO moderation_actions (action, target_kind, target_id, created_at, self_deleted) " +
                "VALUES ('AUTHOR_DELETED', 'BUNDLE', ?, ?, TRUE)",
            bundleId,
            daysAgo(daysAgo)
        )
    }

    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val reporter = member()
        publicBunch(reporter)
        val ids = (0..4).map { published(owner, bunch, "번들 $it") }
        ids.forEach { contentReports.bundle(reporter, it, reason()) }

        return Scene(bunch, ids, reporter)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun published(
        owner: Long,
        bunch: Long,
        title: String
    ): Long {
        val now = Instant.now()
        return bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = title,
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        ).id
    }

    private fun daysAgo(days: Int): Timestamp = Timestamp.from(Instant.now().minus(days.toLong(), ChronoUnit.DAYS))

    // Moves what was done to a bundle to the time [days] ago.
    private fun doneAgo(
        bundleId: Long,
        days: Int
    ) {
        jdbc.update("UPDATE moderation_actions SET created_at = ? WHERE target_id = ?", daysAgo(days), bundleId)
    }

    private fun bunchSuspension(
        bunch: Long,
        period: String,
        startedDaysAgo: Int,
        endsDaysAgo: Int?,
        releasedDaysAgo: Int? = null
    ) {
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at, released_at) VALUES (?, ?, ?, ?, ?)",
            bunch,
            period,
            daysAgo(startedDaysAgo),
            endsDaysAgo?.let(::daysAgo),
            releasedDaysAgo?.let(::daysAgo)
        )
    }

    private fun write(
        writer: Long,
        bundle: Long,
        text: String,
        parent: Long? = null
    ): Long = comments.create(writer, bundle, UUID.randomUUID(), CreateSocialCommentRequest(text, parent)).id

    private fun reason() = SocialContentReportRequest(BunchReportReason.SPAM, null)

    private fun Scene.report(index: Int): Long = jdbc.queryForObject(
        "SELECT s.id FROM report_snapshots s JOIN social_content_reports r ON r.id = s.content_report_id " +
            "WHERE r.target_kind = 'BUNDLE' AND r.target_id = ? ORDER BY s.id DESC LIMIT 1",
        Long::class.java,
        bundles[index]
    )!!

    private fun commentReportNo(commentId: Long): Long = jdbc.queryForObject(
        "SELECT s.id FROM report_snapshots s JOIN social_content_reports r ON r.id = s.content_report_id " +
            "WHERE r.target_kind = 'COMMENT' AND r.target_id = ? ORDER BY s.id DESC LIMIT 1",
        Long::class.java,
        commentId
    )!!

    private fun act(
        number: Long,
        action: String,
        memo: String?
    ): ResultActions = mvc.perform(
        post("/api/v1/admin/reports/$number/actions")
            .cookie(adminCookie())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(mapOf("action" to action, "memo" to memo)))
    ).andExpect(status().isOk)

    private fun unhide(number: Long) {
        mvc.perform(post("/api/v1/admin/reports/$number/unhide").cookie(adminCookie()))
            .andExpect(status().isOk)
    }

    private fun detail(number: Long): JsonNode {
        val response = mvc.perform(get("/api/v1/admin/reports/$number").cookie(adminCookie()))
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

    private data class Scene(
        val bunch: Long,
        val bundles: List<Long>,
        val reporter: Long
    )
}
