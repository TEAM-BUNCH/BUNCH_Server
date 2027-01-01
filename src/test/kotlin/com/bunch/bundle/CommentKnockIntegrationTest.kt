package com.bunch.bundle

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleComment
import com.bunch.bundle.domain.BundleCommentRepository
import com.bunch.bundle.domain.BundleParticipant
import com.bunch.bundle.domain.BundleParticipantRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@SpringBootTest(properties = ["bunch.comment-knock.enabled=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CommentKnockIntegrationTest : BunchIntegrationSupport() {
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var tokens: TokenProvider
    @Autowired private lateinit var sessions: RefreshTokenRepository
    @Autowired private lateinit var bundles: BundleRepository
    @Autowired private lateinit var participants: BundleParticipantRepository
    @Autowired private lateinit var comments: BundleCommentRepository
    @MockitoBean private lateinit var clock: Clock

    private val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val expiry = now.plus(12, ChronoUnit.HOURS)
    private val auth = mutableMapOf<Long, String>()
    private val sessionIds = mutableMapOf<Long, String>()
    private var owner = 0L
    private var sender = 0L
    private var recipient = 0L
    private var bunchId = 0L
    private var draft = 0L
    private val base get() = "/api/v1/bunches/$bunchId"
    private val path get() = "$base/bundles/$draft"
    private val knocks get() = "$path/knocks"

    @BeforeEach
    fun prepareDraft() {
        `when`(clock.instant()).thenReturn(now)
        owner = signedInMember()
        bunchId = create(owner).id
        sender = signedInMember()
        recipient = signedInMember()
        join(sender, issue(owner, bunchId))
        join(recipient, issue(owner, bunchId))
        draft = newDraft()
    }

    private fun signedInMember(): Long {
        val id = member()
        val pair = tokens.generateToken(id, "ROLE_USER")
        val session = tokens.getSessionId(pair.accessToken)
        sessions.save(session, id, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())
        sessionIds[id] = session
        auth[id] = "Bearer ${pair.accessToken}"
        return id
    }

    private fun newDraft(): Long {
        val id = bundles.saveAndFlush(Bundle(bunchId = bunchId, createdBy = owner, createdAt = now)).id
        listOf(owner, sender, recipient).forEach { participate(id, it) }
        return id
    }

    private fun participate(id: Long, who: Long) {
        participants.saveAndFlush(BundleParticipant(bundleId = id, memberId = who, joinedAt = now))
    }

    private fun exclude(who: Long) {
        jdbc.update("DELETE FROM bundle_participants WHERE bundle_id = ? AND member_id = ?", draft, who)
    }

    @AfterEach
    fun cleanup() {
        jdbc.update("DELETE FROM bundle_requests WHERE bunch_id = ?", bunchId)
        jdbc.update("DELETE FROM bundle_comments WHERE bundle_id IN (SELECT id FROM bundles WHERE bunch_id = ?)", bunchId)
        jdbc.update("DELETE FROM bundle_participants WHERE bundle_id IN (SELECT id FROM bundles WHERE bunch_id = ?)", bunchId)
        jdbc.update("DELETE FROM bundles WHERE bunch_id = ?", bunchId)
        sessionIds.forEach { (id, session) -> sessions.delete(session, id) }
    }

    private fun perform(who: Long, request: MockHttpServletRequestBuilder) =
        mvc.perform(request.header(HttpHeaders.AUTHORIZATION, auth.getValue(who)))

    private fun data(who: Long, request: MockHttpServletRequestBuilder): JsonNode {
        val response = perform(who, request).andExpect(status().isOk).andReturn().response
        return mapper.readTree(response.contentAsByteArray).required("data")
    }

    private fun requestFor(ids: List<Long>, key: UUID = UUID.randomUUID()) =
        post(knocks).header("Idempotency-Key", key.toString())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(mapOf("memberIds" to ids)))

    private fun send(who: Long, ids: List<Long>, key: UUID = UUID.randomUUID()) =
        data(who, requestFor(ids, key)).required("results")

    private fun JsonNode.outcome(id: Long) =
        single { it.required("memberId").asLong() == id }.required("status").asText()

    private fun knockCount() = jdbc.queryForObject(
        "SELECT count(*) FROM notifications WHERE bunch_id = ? AND type = 'COMMENT_KNOCK'",
        Long::class.java, bunchId
    )!!

    @Test
    fun `invalid selections never send and earlier draft notifications open read only after exclusion`() {
        for (ids in listOf(emptyList(), listOf(owner), listOf(recipient, recipient), listOf(-1L))) {
            perform(owner, requestFor(ids)).andExpect(status().isBadRequest)
        }
        assertThat(knockCount()).isZero()
        val id = inboxKnock()
        exclude(recipient)
        for (type in listOf("DRAFT_PARTICIPANT_ADDED", "DRAFT_ACTIVITY", "COMMENT_REMINDER",
            "DRAFT_READY_TO_PUBLISH", "DRAFT_PARTICIPANTS_INSUFFICIENT")) {
            jdbc.update("UPDATE notifications SET type = ? WHERE id = ?", type, id)
            assertThat(open(id).required("available").asBoolean()).isTrue()
        }
        perform(recipient, requestFor(listOf(sender))).andExpect(status().isForbidden)
    }

    @Test
    fun `only participants can list or send even when the caller administers the bunch`() {
        exclude(owner)
        perform(sender, requestFor(listOf(sender))).andExpect(status().isBadRequest)
        for (who in listOf(owner, signedInMember())) {
            perform(who, get(knocks)).andExpect(status().isForbidden)
            perform(who, requestFor(listOf(recipient))).andExpect(status().isForbidden)
        }
        assertThat(knockCount()).isZero()
    }

    @Test
    fun `blank comments qualify and stale targets fail individually without adding unselected members`() {
        comments.saveAndFlush(BundleComment(bundleId = draft, memberId = recipient, content = " \n\t "))
        val targets = data(owner, get(knocks)).required("members").map { it.required("memberId").asLong() }
        assertThat(targets).containsExactly(sender, recipient)
        comments.saveAndFlush(BundleComment(bundleId = draft, memberId = sender, content = "작성 완료"))
        val late = member()
        join(late, issue(owner, bunchId))
        participate(draft, late)
        val key = UUID.randomUUID()
        val results = send(owner, targets, key)
        assertThat(results.size()).isEqualTo(2)
        assertThat(results.outcome(sender)).isEqualTo("ALREADY_COMMENTED")
        assertThat(results.outcome(recipient)).isEqualTo("SENT")
        assertThat(data(owner, get(knocks)).required("members").map { it.required("memberId").asLong() })
            .containsExactly(recipient, late)
        exclude(recipient)
        assertThat(send(owner, targets, key)).isEqualTo(results)
        assertThat(send(owner, targets).outcome(recipient)).isEqualTo("NOT_PARTICIPANT")
        perform(owner, requestFor(listOf(sender), key)).andExpect(status().isConflict)
        assertThat(knockCount()).isEqualTo(1L)
    }

    @Test
    fun `cooldown survives rejoining and expires exactly at twelve hours while old keys still replay`() {
        val ids = listOf(recipient)
        val key = UUID.randomUUID()
        val first = send(owner, ids, key)
        assertThat(first.outcome(recipient)).isEqualTo("SENT")
        exclude(recipient)
        participate(draft, recipient)
        val original = draft
        draft = newDraft()
        assertThat(send(sender, ids).outcome(recipient)).isEqualTo("SENT")
        draft = original
        `when`(clock.instant()).thenReturn(expiry.minusMillis(1))
        val row = data(sender, get(knocks)).required("members").single { it["memberId"].asLong() == recipient }
        assertThat(Instant.parse(row.required("nextAvailableAt").asText())).isEqualTo(expiry)
        val blockedKey = UUID.randomUUID()
        val blocked = send(sender, ids, blockedKey)
        assertThat(blocked.outcome(recipient)).isEqualTo("COOLDOWN")
        `when`(clock.instant()).thenReturn(expiry)
        assertThat(send(owner, ids, key)).isEqualTo(first)
        assertThat(send(sender, ids, blockedKey)).isEqualTo(blocked)
        assertThat(send(sender, ids).outcome(recipient)).isEqualTo("SENT")
        assertThat(knockCount()).isEqualTo(3L)
    }

    @Test
    fun `concurrent retries return identical successful results and write one inbox item`() {
        val key = UUID.randomUUID()
        val responses = concurrently(List(2) { { send(sender, listOf(recipient), key) } }).map { it.getOrThrow() }
        assertThat(responses.first().outcome(recipient)).isEqualTo("SENT")
        assertThat(responses.last()).isEqualTo(responses.first())
        assertThat(knockCount()).isEqualTo(1L)
    }

    @Test
    fun `different senders racing a batch and single knock share one recipient cooldown`() {
        val (batch, single) = concurrently(listOf(
            { send(owner, listOf(sender, recipient)) },
            { send(sender, listOf(recipient)) }
        )).map { it.getOrThrow() }
        assertThat(batch.outcome(sender)).isEqualTo("SENT")
        assertThat(listOf(batch.outcome(recipient), single.outcome(recipient)))
            .containsExactlyInAnyOrder("SENT", "COOLDOWN")
        assertThat(knockCount()).isEqualTo(2L)
    }

    private fun inboxKnock(): Long {
        assertThat(send(sender, listOf(recipient)).outcome(recipient)).isEqualTo("SENT")
        val item = data(recipient, get("$base/notifications")).required("items")
            .single { it["type"].asText() == "COMMENT_KNOCK" }
        assertThat(item.required("body").asText()).contains("제목 미정")
        return item.required("id").asLong()
    }

    private fun open(id: Long) = data(recipient, post("$base/notifications/$id/open"))

    @Test
    fun `former participant opens read only then gets publication details from the same knock`() {
        val id = inboxKnock()
        exclude(recipient)
        val opened = open(id)
        assertThat(opened.required("available").asBoolean()).isTrue()
        assertThat(opened.required("target").required("kind").asText()).isEqualTo("DRAFT")
        assertThat(opened["target"].required("bundleId").asLong()).isEqualTo(draft)
        val permissions = data(recipient, get(path)).required("permissions")
        assertThat(permissions.required("canEdit").asBoolean()).isFalse()
        assertThat(permissions.required("participant").asBoolean()).isFalse()
        jdbc.update("UPDATE bundles SET status = 'PUBLISHED', published_by = ?, published_at = now() WHERE id = ?", owner, draft)
        val published = open(id)
        assertThat(published.required("publishedDraft").required("bundleId").asLong()).isEqualTo(draft)
        assertThat(published.required("readAt")).isEqualTo(opened.required("readAt"))
    }

    @Test
    fun `losing bunch access prevents navigation even if the draft still exists`() {
        val id = inboxKnock()
        exclude(recipient)
        jdbc.update("DELETE FROM bunch_memberships WHERE bunch_id = ? AND member_id = ?", bunchId, recipient)
        val opened = open(id)
        assertThat(opened.required("available").asBoolean()).isFalse()
        assertThat(opened.required("target").isNull).isTrue()
        assertThat(opened.required("readAt").isTextual).isTrue()
    }

    @Test
    fun `commenting preserves inbox and deleting the draft removes navigation only`() {
        val id = inboxKnock()
        comments.saveAndFlush(BundleComment(bundleId = draft, memberId = recipient, content = "작성 완료"))
        assertThat(open(id).required("available").asBoolean()).isTrue()
        jdbc.update("DELETE FROM bundle_comments WHERE bundle_id = ?", draft)
        jdbc.update("DELETE FROM bundle_participants WHERE bundle_id = ?", draft)
        jdbc.update("DELETE FROM bundles WHERE id = ?", draft)
        val deleted = open(id)
        assertThat(deleted.required("available").asBoolean()).isFalse()
        assertThat(deleted.required("target").isNull).isTrue()
        assertThat(knockCount()).isEqualTo(1L)
    }
}
