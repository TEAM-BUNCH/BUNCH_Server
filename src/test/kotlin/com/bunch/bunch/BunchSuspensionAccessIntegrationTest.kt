package com.bunch.bunch

import com.bunch.bunch.domain.Visibility
import com.bunch.bunch.api.dto.BunchDeletionRequest
import com.bunch.bunch.api.dto.BunchMembershipExitRequest
import com.bunch.bunch.api.dto.InvitationRequest
import com.bunch.bunch.api.dto.OwnerTransferRequest
import com.bunch.bunch.application.BunchDeletionService
import com.bunch.bunch.application.BunchListService
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.api.dto.BundleActor
import com.bunch.bundle.infra.websocket.BundleRealtimeAuthorizationInterceptor
import com.bunch.bundle.infra.websocket.BundleRealtimeSessionRegistry
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.messaging.MessageChannel
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.messaging.support.MessageBuilder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.net.URI
import java.time.Instant
import java.util.UUID

/** Nobody uses a suspended bunch, and nothing else is kept from anyone (admin specification 9.3.12 logic 3). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BunchSuspensionAccessIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var myBunches: BunchListService

    @Autowired
    private lateinit var realtime: BundleRealtimeAuthorizationInterceptor

    @Autowired
    private lateinit var connections: BundleRealtimeSessionRegistry

    private val sessionIds = mutableListOf<Pair<String, Long>>()

    @AfterEach
    fun release() {
        jdbc.update("DELETE FROM bunch_suspensions")
        jdbc.update("DELETE FROM bundles")
        sessionIds.forEach { (sid, memberId) -> sessions.delete(sid, memberId) }
    }

    @Test
    fun `the members of a suspended bunch use none of it until it is released`() {
        val scene = scene()
        val used = listOf(
            "photos",
            "notifications",
            "recommended-bundles",
            "bundles?status=DRAFT",
            "bundles/${scene.draft}",
            "followers",
            "following"
        ).map { "/api/v1/bunches/${scene.bunch}/$it" }
        used.forEach { read(scene.mate, it).andExpect(status().isOk) }

        suspend(scene.bunch)

        used.forEach { read(scene.mate, it).refused(ErrorCode.BUNCH_SUSPENDED) }
        send(scene.mate, HttpMethod.POST, "/api/v1/bunches/${scene.bunch}/invitations")
            .refused(ErrorCode.BUNCH_SUSPENDED)
            .andExpect(jsonPath("$.error.detail.permanent").value(true))
        // Switching to it stays open for the tap on the suspension push (5.12.2); the rest stays closed.
        send(scene.mate, HttpMethod.PUT, "/api/v1/bunches/${scene.bunch}/last-used").andExpect(status().isOk)
        used.forEach { read(scene.mate, it).refused(ErrorCode.BUNCH_SUSPENDED) }
        listOf(HttpMethod.PUT, HttpMethod.DELETE).forEach {
            send(scene.mate, it, "/api/v1/feed/advertisements/1/like").refused(ErrorCode.BUNCH_SUSPENDED)
        }

        release(scene.bunch)
        used.forEach { read(scene.mate, it).andExpect(status().isOk) }
    }

    @Test
    fun `the members still come in, read what was published and leave`() {
        val scene = scene()
        suspend(scene.bunch)

        listOf(
            "home",
            "members",
            "memberships",
            "published-bundles",
            "published-bundles/${scene.published}",
            "bundles?status=PUBLISHED",
            "bundles/${scene.published}"
        ).forEach { read(scene.mate, "/api/v1/bunches/${scene.bunch}/$it").andExpect(status().isOk) }

        val listed = myBunches.list(scene.mate).activeBunches.associateBy { it.bunch.id }
        assertThat(listed.getValue(scene.bunch).suspension!!.permanent).isTrue()
        assertThat(listed.getValue(scene.own).suspension).isNull()

        val mine = jdbc.queryForMap(
            "SELECT m.id, b.membership_version AS version FROM bunch_memberships m " +
                "JOIN bunches b ON b.id = m.bunch_id " +
                "WHERE m.bunch_id = ? AND m.member_id = ? AND m.status = 'ACTIVE'",
            scene.bunch,
            scene.mate
        )
        send(
            scene.mate,
            HttpMethod.POST,
            "/api/v1/bunches/${scene.bunch}/leave",
            BunchMembershipExitRequest((mine["id"] as Number).toLong(), (mine["version"] as Number).toLong())
        ).andExpect(status().isOk)
    }

    @Test
    fun `a bunch deleted while suspended is answered as deleted`() {
        val scene = scene()
        val path = "/api/v1/bunches/${scene.outsiderBunch}/home"
        suspend(scene.outsiderBunch)
        read(scene.owner, path).refused(ErrorCode.BUNCH_PROFILE_SUSPENDED)

        jdbc.update("DELETE FROM bunch_memberships WHERE bunch_id = ?", scene.outsiderBunch)
        jdbc.update("DELETE FROM bunches WHERE id = ?", scene.outsiderBunch)

        read(scene.owner, path).refused(ErrorCode.BUNCH_DELETED)
    }

    @Test
    fun `others are not shown a suspended bunch and cannot follow or join it`() {
        val scene = scene()
        val invitation = issue(scene.owner, scene.bunch)
        val shown = listOf("home", "members", "published-bundles", "followers", "following")
            .map { "/api/v1/bunches/${scene.bunch}/$it" }
        val follow = "/api/v1/bunches/${scene.outsiderBunch}/following/${scene.bunch}"
        shown.forEach { read(scene.outsider, it).andExpect(status().isOk) }

        suspend(scene.bunch)

        shown.forEach {
            read(scene.outsider, it)
                .refused(ErrorCode.BUNCH_PROFILE_SUSPENDED)
                .andExpect(jsonPath("$.error.detail").doesNotExist())
        }
        send(scene.outsider, HttpMethod.PUT, follow).refused(ErrorCode.BUNCH_PROFILE_SUSPENDED)
        assertError(ErrorCode.BUNCH_SUSPENDED) { join(member(), invitation) }
        // Their own bunch and others are as before.
        read(scene.outsider, "/api/v1/bunches/${scene.outsiderBunch}/home").andExpect(status().isOk)
        read(scene.outsider, "/api/v1/bunches/${scene.outsiderBunch}/photos").andExpect(status().isOk)

        release(scene.bunch)
        shown.forEach { read(scene.outsider, it).andExpect(status().isOk) }
        send(scene.outsider, HttpMethod.PUT, follow).andExpect(status().isOk)
    }

    @Test
    fun `nothing is done in the name of a suspended current bunch until another one is chosen`() {
        val scene = scene()
        val elsewhere = published(scene.outsiderBunch, scene.outsider)
        val like = "/api/v1/bundles/$elsewhere/like"
        bunches.updateLastUsed(scene.mate, scene.bunch)
        send(scene.mate, HttpMethod.PUT, like).andExpect(status().isOk)

        suspend(scene.bunch)

        send(scene.mate, HttpMethod.PUT, like).refused(ErrorCode.BUNCH_SUSPENDED)
        send(scene.mate, HttpMethod.DELETE, like).refused(ErrorCode.BUNCH_SUSPENDED)
        send(
            scene.mate,
            HttpMethod.POST,
            "/api/v1/bundles/$elsewhere/comments",
            mapOf("content" to "댓글")
        ).refused(ErrorCode.BUNCH_SUSPENDED)

        send(scene.mate, HttpMethod.PUT, "/api/v1/bunches/${scene.own}/last-used").andExpect(status().isOk)
        send(scene.mate, HttpMethod.PUT, like).andExpect(status().isOk)
    }

    @Test
    fun `recent searches are not kept or removed in the name of a suspended current bunch`() {
        val scene = scene()
        val kept = "/api/v1/bunches/recent-searches/${scene.outsiderBunch}"
        val all = "/api/v1/bunches/recent-searches"
        bunches.updateLastUsed(scene.mate, scene.bunch)
        send(scene.mate, HttpMethod.PUT, kept).andExpect(status().isOk)

        suspend(scene.bunch)

        send(scene.mate, HttpMethod.PUT, kept).refused(ErrorCode.BUNCH_SUSPENDED)
        send(scene.mate, HttpMethod.DELETE, kept).refused(ErrorCode.BUNCH_SUSPENDED)
        send(scene.mate, HttpMethod.DELETE, all).refused(ErrorCode.BUNCH_SUSPENDED)
        assertThat(count("bunch_recent_searches")).isEqualTo(1)

        send(scene.mate, HttpMethod.PUT, "/api/v1/bunches/${scene.own}/last-used").andExpect(status().isOk)
        send(scene.mate, HttpMethod.PUT, kept).andExpect(status().isOk)
        send(scene.mate, HttpMethod.DELETE, all).andExpect(status().isOk)
    }

    @Test
    fun `the search screen is not answered or acted on for a suspended current bunch`() {
        val scene = scene()
        val reads = listOf("recent-searches", "recommendations", "search?query=B").map { "/api/v1/bunches/$it" }
        bunches.updateLastUsed(scene.mate, scene.bunch)
        reads.forEach { read(scene.mate, it).andExpect(status().isOk) }

        suspend(scene.bunch)

        reads.forEach { read(scene.mate, it).refused(ErrorCode.BUNCH_SUSPENDED) }
        send(scene.mate, HttpMethod.PUT, "/api/v1/bunches/${scene.bunch}/following/${scene.outsiderBunch}")
            .refused(ErrorCode.BUNCH_SUSPENDED)
        assertThat(count("bunch_follows")).isZero()

        send(scene.mate, HttpMethod.PUT, "/api/v1/bunches/${scene.own}/last-used").andExpect(status().isOk)
        reads.forEach { read(scene.mate, it).andExpect(status().isOk) }
    }

    @Test
    fun `a member without a bunch still uses the search screen`() {
        val loner = member()

        listOf("recent-searches", "recommendations", "search?query=B")
            .forEach { read(loner, "/api/v1/bunches/$it").andExpect(status().isOk) }
    }

    @Test
    fun `a suspended bunch with other members is not deleted`() {
        val scene = scene()
        suspend(scene.bunch)

        send(scene.owner, HttpMethod.POST, "/api/v1/bunches/${scene.bunch}/deletion", deletion(scene))
            .refused(ErrorCode.BUNCH_SUSPENDED)

        assertThat(count("bunches WHERE id = ${scene.bunch}")).isEqualTo(1)
    }

    @Test
    fun `a main manager alone in a suspended bunch deletes it`() {
        val scene = scene()
        val mine = scene.copy(owner = scene.outsider, bunch = scene.outsiderBunch)
        suspend(mine.bunch)

        send(mine.owner, HttpMethod.POST, "/api/v1/bunches/${mine.bunch}/deletion", deletion(mine))
            .andExpect(status().isOk)

        assertThat(count("bunches WHERE id = ${mine.bunch}")).isZero()
    }

    @Test
    fun `the main manager of a suspended bunch hands it over and leaves`() {
        val scene = scene()
        suspend(scene.bunch)

        send(
            scene.owner,
            HttpMethod.POST,
            "/api/v1/bunches/${scene.bunch}/owner-transfer",
            OwnerTransferRequest(
                membershipId(scene.bunch, scene.owner),
                membershipVersion(scene.bunch),
                membershipId(scene.bunch, scene.mate)
            )
        ).andExpect(status().isOk)
        send(
            scene.owner,
            HttpMethod.POST,
            "/api/v1/bunches/${scene.bunch}/leave",
            BunchMembershipExitRequest(membershipId(scene.bunch, scene.owner), membershipVersion(scene.bunch))
        ).andExpect(status().isOk)
    }

    @Test
    fun `a member of a suspended current bunch creates a bunch and joins another`() {
        val scene = scene()
        val invitation = issue(scene.outsider, scene.outsiderBunch)
        bunches.updateLastUsed(scene.mate, scene.bunch)
        suspend(scene.bunch)

        send(scene.mate, HttpMethod.POST, "/api/v1/bunches", request()).andExpect(status().isOk)
        bunches.updateLastUsed(scene.mate, scene.bunch)
        send(scene.mate, HttpMethod.POST, "/api/v1/invitations/join", InvitationRequest(invitation.url))
            .andExpect(status().isOk)
    }

    private fun deletion(scene: Scene) = BunchDeletionRequest(
        membershipId(scene.bunch, scene.owner),
        membershipVersion(scene.bunch),
        BunchDeletionService.DELETE_CONFIRMATION
    )

    private fun membershipId(
        bunch: Long,
        member: Long
    ): Long = jdbc.queryForObject(
        "SELECT id FROM bunch_memberships WHERE bunch_id = ? AND member_id = ? AND status = 'ACTIVE'",
        Long::class.java,
        bunch,
        member
    )!!

    private fun membershipVersion(bunch: Long): Long = jdbc.queryForObject(
        "SELECT membership_version FROM bunches WHERE id = ?",
        Long::class.java,
        bunch
    )!!

    @Test
    fun `no draft of a suspended bunch is watched in real time`() {
        val scene = scene()
        val topic = "/topic/bunches/${scene.bunch}/bundles/${scene.draft}"
        assertThat(subscribes(scene.mate, topic)).isTrue()

        suspend(scene.bunch)
        assertThat(subscribes(scene.mate, topic)).isFalse()

        release(scene.bunch)
        assertThat(subscribes(scene.mate, topic)).isTrue()
    }

    // The mate belongs to the bunch that gets suspended and to one of their own.
    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val mate = member()
        val own = publicBunch(mate)
        join(mate, issue(owner, bunch))
        val outsider = member()
        val outsiderBunch = publicBunch(outsider)
        val draft = bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = mate,
                status = BundleStatus.DRAFT,
                title = "초안",
                visibility = Visibility.PUBLIC,
                createdAt = Instant.now()
            )
        ).id
        jdbc.update(
            "INSERT INTO bundle_participants (bundle_id, member_id, joined_at) VALUES (?, ?, now())",
            draft,
            mate
        )

        return Scene(owner, mate, bunch, own, draft, published(bunch, owner), outsider, outsiderBunch)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun published(
        bunch: Long,
        writer: Long
    ): Long {
        val now = Instant.now()
        return bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = writer,
                status = BundleStatus.PUBLISHED,
                title = "공개 번들",
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        ).id
    }

    private fun suspend(bunch: Long) {
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'PERMANENT', now(), NULL)",
            bunch
        )
    }

    private fun release(bunch: Long) {
        jdbc.update("UPDATE bunch_suspensions SET released_at = now() WHERE bunch_id = ?", bunch)
    }

    private fun subscribes(
        memberId: Long,
        topic: String
    ): Boolean {
        val connection = UUID.randomUUID().toString()
        connections.bind(connection, BundleActor(memberId, "session-$memberId"))
        val accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE)
        accessor.sessionId = connection
        accessor.subscriptionId = "0"
        accessor.destination = topic
        val message = MessageBuilder.createMessage(ByteArray(0), accessor.messageHeaders)
        val passed = realtime.preSend(message, MessageChannel { _, _ -> true }) != null
        connections.remove(connection)

        return passed
    }

    private fun read(
        memberId: Long,
        path: String
    ): ResultActions = send(memberId, HttpMethod.GET, path)

    private fun send(
        memberId: Long,
        method: HttpMethod,
        path: String,
        body: Any? = null
    ): ResultActions {
        val sent = request(method, URI.create(path))
            .header(HttpHeaders.AUTHORIZATION, bearer(memberId))
            .header("Idempotency-Key", UUID.randomUUID().toString())
        if (body != null) sent.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))

        return mvc.perform(sent)
    }

    private fun ResultActions.refused(code: ErrorCode): ResultActions =
        andExpect(status().`is`(code.status)).andExpect(jsonPath("$.error.code").value(code.code))

    private fun bearer(memberId: Long): String {
        val pair = tokens.generateToken(memberId, "ROLE_USER")
        val sid = tokens.getSessionId(pair.accessToken)
        sessions.save(sid, memberId, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())
        sessionIds += sid to memberId

        return "Bearer ${pair.accessToken}"
    }

    private data class Scene(
        val owner: Long,
        val mate: Long,
        val bunch: Long,
        val own: Long,
        val draft: Long,
        val published: Long,
        val outsider: Long,
        val outsiderBunch: Long
    )
}
