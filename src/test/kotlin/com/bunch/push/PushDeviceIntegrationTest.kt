package com.bunch.push

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.notification.domain.NotificationType
import com.bunch.push.application.PushJobWriter
import com.bunch.push.domain.PushDeviceRepository
import com.bunch.push.domain.PushJob
import com.bunch.push.domain.PushJobRepository
import com.bunch.push.domain.PushJobStatus
import com.bunch.push.domain.PushAlert
import com.bunch.push.domain.PushAps
import com.bunch.push.domain.PushPayload
import com.bunch.push.infra.DeviceTokenCipher
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@SpringBootTest(
    properties = [
        "notification.push.fcm.enabled=true",
        "notification.push.fcm.environment=SANDBOX",
        "notification.push.fcm.project-id=bunch-test",
        "notification.push.fcm.client-email=mock@example.test",
        "notification.push.fcm.private-key=unused",
        "notification.push.apns.sandbox-topic=com.bunch.integration.test",
        "notification.push.apns.production-topic=com.bunch.integration.test.production",
        "notification.push.device-encryption-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    ]
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PushDeviceIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var mapper: ObjectMapper

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Autowired
    private lateinit var devices: PushDeviceRepository

    @Autowired
    private lateinit var jobs: PushJobRepository

    @Autowired
    private lateinit var writer: PushJobWriter

    @Autowired
    private lateinit var cipher: DeviceTokenCipher

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val sessionIds = mutableListOf<Pair<String, Long>>()

    @BeforeEach
    fun cleanPushRowsBeforeTest() {
        jdbc.update("DELETE FROM push_jobs")
        jdbc.update("DELETE FROM push_devices")
        jdbc.update("DELETE FROM push_preferences")
    }

    @AfterEach
    fun cleanPushRowsAndSessionsAfterTest() {
        jdbc.update("DELETE FROM push_jobs")
        jdbc.update("DELETE FROM push_devices")
        jdbc.update("DELETE FROM push_preferences")
        sessionIds.forEach { (sessionId, memberId) -> sessions.delete(sessionId, memberId) }
        sessionIds.clear()
    }

    @Test
    fun `active session registers variable length hex tokens and persists encrypted JPA fields`() {
        val memberId = member()
        val auth = sessionFor(memberId)
        val firstInstallation = UUID.randomUUID()
        val secondInstallation = UUID.randomUUID()
        val firstToken = "A1".repeat(17)
        val secondToken = "b2".repeat(33)

        register(auth, firstInstallation, firstToken)
            .expectSuccessEnvelope()
            .andExpect(jsonPath("$.data.installationId").value(firstInstallation.toString()))
            .andExpect(jsonPath("$.data.environment").value("SANDBOX"))
            .andExpect(jsonPath("$.data.authorizationStatus").value("AUTHORIZED"))
        register(auth, secondInstallation, secondToken)
            .expectSuccessEnvelope()
            .andExpect(jsonPath("$.data.installationId").value(secondInstallation.toString()))

        val persisted = devices.findAllByMemberId(memberId).associateBy { it.installationId }
        assertThat(persisted).containsKeys(firstInstallation, secondInstallation)
        assertThat(cipher.decrypt(persisted.getValue(firstInstallation).tokenCiphertext))
            .isEqualTo(firstToken.lowercase())
        assertThat(cipher.decrypt(persisted.getValue(secondInstallation).tokenCiphertext))
            .isEqualTo(secondToken)
        assertThat(persisted.values.map { it.tokenHash })
            .allMatch { it.length == 64 && it.matches(Regex("[0-9a-f]{64}")) }

        assertThat(dbType("push_devices", "token_ciphertext")).isEqualTo("bytea")
        assertThat(dbType("push_devices", "token_hash")).isEqualTo("character")
        assertThat(dbType("push_preferences", "types")).isEqualTo("jsonb")
        assertThat(dbType("push_jobs", "payload")).isEqualTo("jsonb")
    }

    @Test
    fun `active session JWT is required to register a completed member and incomplete signup is rejected`() {
        val incompleteMemberId = member(completed = false)

        register(sessionFor(incompleteMemberId), UUID.randomUUID(), "c3".repeat(17))
            .expectError(ErrorCode.SIGNUP_INCOMPLETE)
    }

    @Test
    fun `foreign active session cannot delete another member device`() {
        val ownerId = member()
        val owner = sessionFor(ownerId)
        val installationId = UUID.randomUUID()
        register(owner, installationId, "d4".repeat(17)).expectSuccessEnvelope()
        val other = sessionFor(member())

        unregister(other, installationId)
            .expectError(ErrorCode.RESOURCE_NOT_FOUND)

        assertThat(devices.findAllByMemberId(ownerId)).hasSize(1)
    }

    @Test
    fun `HTTP logout removes only same sid devices cancels their jobs and repeat is unauthorized`() {
        val memberId = member()
        val firstSession = sessionFor(memberId)
        val secondSession = sessionFor(memberId)
        val firstInstallation = UUID.randomUUID()
        val secondInstallation = UUID.randomUUID()
        register(firstSession, firstInstallation, "d4".repeat(17)).expectSuccessEnvelope()
        register(secondSession, secondInstallation, "e5".repeat(17)).expectSuccessEnvelope()

        val devicesByInstallation = devices.findAllByMemberId(memberId).associateBy { it.installationId }
        val bunchId = create(memberId).id
        val createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val firstJobId = UUID.randomUUID()
        val secondJobId = UUID.randomUUID()
        jobs.saveAndFlush(
            testJob(
                firstJobId,
                devicesByInstallation.getValue(firstInstallation).id,
                memberId,
                UUID.fromString(firstSession.sessionId),
                bunchId,
                createdAt
            )
        )
        jobs.saveAndFlush(
            testJob(
                secondJobId,
                devicesByInstallation.getValue(secondInstallation).id,
                memberId,
                UUID.fromString(secondSession.sessionId),
                bunchId,
                createdAt
            )
        )

        logout(firstSession).expectEmptySuccess()

        assertThat(sessions.isActive(firstSession.sessionId, memberId)).isFalse()
        assertThat(sessions.isActive(secondSession.sessionId, memberId)).isTrue()
        assertThat(devices.findAllByMemberId(memberId).map { it.installationId })
            .containsExactly(secondInstallation)
        assertThat(jobs.findById(firstJobId).orElseThrow().status)
            .isEqualTo(PushJobStatus.CANCELLED)
        assertThat(jobs.findById(secondJobId).orElseThrow().status)
            .isEqualTo(PushJobStatus.PENDING)

        logout(firstSession).expectError(ErrorCode.UNAUTHORIZED)
        assertThat(devices.findAllByMemberId(memberId).map { it.installationId })
            .containsExactly(secondInstallation)
        assertThat(jobs.findById(secondJobId).orElseThrow().status)
            .isEqualTo(PushJobStatus.PENDING)
    }

    @Test
    fun `logout does not hold job locks while waiting for a device rebinding`() {
        val memberId = member()
        val auth = sessionFor(memberId)
        register(auth, UUID.randomUUID(), "ab".repeat(17)).expectSuccessEnvelope()
        val device = devices.findAllByMemberId(memberId).single()
        val jobId = UUID.randomUUID()
        jobs.saveAndFlush(testJob(jobId, device.id, memberId, UUID.fromString(auth.sessionId),
            create(memberId).id, Instant.now().truncatedTo(ChronoUnit.MICROS)))
        val executor = Executors.newSingleThreadExecutor()
        lateinit var pending: Future<MvcResult>
        try {
            TransactionTemplate(transactionManager).executeWithoutResult {
                devices.findLocked(device.id)
                val holder = jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
                pending = executor.submit<MvcResult> { logout(auth).andReturn() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var blocked = false
                while (!blocked && System.nanoTime() < deadline) {
                    blocked = jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))",
                        Boolean::class.java, holder
                    )!!
                    if (!blocked) Thread.sleep(20)
                }
                check(blocked) { "logout did not reach the held device lock" }
                assertThat(jdbc.queryForObject("SELECT id FROM push_jobs WHERE id = ? FOR UPDATE NOWAIT",
                    UUID::class.java, jobId)).isEqualTo(jobId)
            }
            assertThat(pending.get(10, TimeUnit.SECONDS).response.status).isEqualTo(200)
        } finally {
            executor.shutdownNow()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `same installation and session registration is a no-op that preserves pending job`() {
        val memberId = member()
        val auth = sessionFor(memberId)
        val installationId = UUID.randomUUID()
        val token = "e5".repeat(17)
        register(auth, installationId, token).expectSuccessEnvelope()
        val device = devices.findAllByMemberId(memberId).single()
        val bunchId = create(memberId).id
        val jobId = UUID.randomUUID()
        val createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS)
        jobs.saveAndFlush(testJob(jobId, device.id, memberId, UUID.fromString(auth.sessionId), bunchId, createdAt))

        register(auth, installationId, token.uppercase()).expectSuccessEnvelope()

        val replayedDevice = devices.findAllByMemberId(memberId).single()
        val replayedJob = jobs.findById(jobId).orElseThrow()
        assertThat(replayedDevice.id).isEqualTo(device.id)
        assertThat(replayedJob.status).isEqualTo(PushJobStatus.PENDING)
        assertThat(replayedJob.deviceId).isEqualTo(device.id)
    }

    @Test
    fun `same token on a new installation binds the new session and cancels the old device job`() {
        val memberId = member()
        val oldAuth = sessionFor(memberId)
        val newAuth = sessionFor(memberId)
        val oldInstallationId = UUID.randomUUID()
        val newInstallationId = UUID.randomUUID()
        val token = "f6".repeat(33)
        register(oldAuth, oldInstallationId, token).expectSuccessEnvelope()
        val oldDevice = devices.findAllByMemberId(memberId).single()
        val bunchId = create(memberId).id
        val jobId = UUID.randomUUID()
        val createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS)
        jobs.saveAndFlush(
            testJob(jobId, oldDevice.id, memberId, UUID.fromString(oldAuth.sessionId), bunchId, createdAt)
        )

        register(newAuth, newInstallationId, token).expectSuccessEnvelope()

        val currentDevice = devices.findAllByMemberId(memberId).single()
        val oldJob = jobs.findById(jobId).orElseThrow()
        assertThat(currentDevice.installationId).isEqualTo(newInstallationId)
        assertThat(currentDevice.sessionId).isEqualTo(UUID.fromString(newAuth.sessionId))
        assertThat(currentDevice.sessionId).isNotEqualTo(UUID.fromString(oldAuth.sessionId))
        assertThat(oldJob.status).isEqualTo(PushJobStatus.CANCELLED)
    }

    @Test
    fun `concurrent preference patches merge different categories and preserve existing enabled value`() {
        val memberId = member()
        val auth = sessionFor(memberId)
        patchPreferences(auth, """{"enabled":false,"categories":{"MEMBER_ROLE":false}}""")
            .expectSuccessEnvelope()
            .andExpect(jsonPath("$.data.enabled").value(false))

        val results = concurrently(
            listOf(
                { patchPreferences(auth, """{"categories":{"FOLLOW":false}}""").andReturn() },
                { patchPreferences(auth, """{"categories":{"BUNDLE_NEWS":false}}""").andReturn() }
            )
        )
        results.forEach { result ->
            assertThat(result.isSuccess).isTrue()
            assertThat(result.getOrThrow().response.status).isEqualTo(200)
        }

        getPreferences(auth)
            .expectSuccessEnvelope()
            .andExpect(jsonPath("$.data.enabled").value(false))
            .andExpect(jsonPath("$.data.categories.MEMBER_ROLE").value(false))
            .andExpect(jsonPath("$.data.categories.FOLLOW").value(false))
            .andExpect(jsonPath("$.data.categories.BUNDLE_NEWS").value(false))
            .andExpect(jsonPath("$.data.categories.REACTION").value(true))
    }

    @Test
    fun `preference patch rejects unknown category and non boolean value`() {
        val auth = sessionFor(member())

        patchPreferences(auth, """{"categories":{"NOT_A_CATEGORY":true}}""")
            .expectError(ErrorCode.INVALID_INPUT)
        patchPreferences(auth, """{"categories":{"MEMBER_JOINED":true}}""")
            .expectError(ErrorCode.INVALID_INPUT)
        patchPreferences(auth, """{"categories":{"FOLLOW":"false"}}""")
            .expectError(ErrorCode.INVALID_JSON)
        patchPreferences(auth, """{"categories":{"FOLLOW":0}}""")
            .expectError(ErrorCode.INVALID_JSON)
        patchPreferences(auth, """{"categories":{"FOLLOW":null}}""")
            .expectError(ErrorCode.INVALID_JSON)
        patchPreferences(auth, """{"enabled":"false"}""")
            .expectError(ErrorCode.INVALID_JSON)
    }

    @Test
    fun `android binding preserves case and pending replay then cancels on account transfer and logout`() {
        val first = member()
        val second = member()
        val auth = sessionFor(first)
        val other = sessionFor(second)
        val installation = UUID.randomUUID()
        val token = "cAbCdEfGhIjKlMnOpQrS01"
        fcm(auth, installation, token).expectSuccessEnvelope()
            .andExpect(jsonPath("$.data.deviceToken").doesNotExist())
        val device = devices.findAllByMemberId(first).single()
        assertThat(device.topic).isEqualTo("bunch-test")
        assertThat(device.provider.name).isEqualTo("FCM_ANDROID")
        assertThat(cipher.decrypt(device.tokenCiphertext)).isEqualTo(token)
        val job = jobs.saveAndFlush(testJob(
            UUID.randomUUID(), device.id, first, UUID.fromString(auth.sessionId), create(first).id, Instant.now()
        ))
        fcm(auth, installation, token).expectSuccessEnvelope()
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.PENDING)
        fcm(other, UUID.randomUUID(), token.lowercase()).expectSuccessEnvelope()
        assertThat(devices.findAllByMemberId(first)).hasSize(1)
        fcm(other, installation, token).expectSuccessEnvelope()
        assertThat(jobs.findById(job.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(devices.findAllByMemberId(first)).isEmpty()
        assertThat(devices.findAllByMemberId(second)).hasSize(2)
        fcm(other, installation, "dAbCdEfGhIjKlMnOpQrS02").expectSuccessEnvelope()
        assertThat(devices.findAllByMemberId(second).single { it.installationId == installation }.provider.name)
            .isEqualTo("FCM_ANDROID")
        logout(other).andExpect(status().isOk)
        assertThat(devices.findAllByMemberId(second)).isEmpty()
    }

    @Test
    fun `FCM endpoint rejects wrong environment platform permission and malformed identifiers`() {
        val auth = sessionFor(member())
        val id = UUID.randomUUID()
        fcm(auth, id, "cAbCdEfGhIjKlMnOpQrS01", environment = "PRODUCTION").andExpect(status().isBadRequest)
        fcm(auth, id, "cAbCdEfGhIjKlMnOpQrS01", "APNS").andExpect(status().isBadRequest)
        fcm(auth, id, "cAbCdEfGhIjKlMnOpQrS01", permission = "PROVISIONAL").andExpect(status().isBadRequest)
        listOf("", "a b", "ab".repeat(32), "fcm:token", "토큰", "ExpoPushToken[abc]", "ExponentPushToken[abc]", "a".repeat(4097)).forEach {
            fcm(auth, id, it).andExpect(status().isBadRequest)
        }
        assertThat(devices.count()).isZero()
    }

    @Test
    fun `concurrent cross-platform FID registration of one target leaves a single owner`() {
        val accounts = listOf(sessionFor(member()), sessionFor(member()))
        val pool = Executors.newFixedThreadPool(2)
        val start = java.util.concurrent.CyclicBarrier(2)
        try {
            val requests = accounts.mapIndexed { index, auth ->
                pool.submit<Int> {
                    start.await(5, TimeUnit.SECONDS)
                    val platform = if (index == 0) "ANDROID" else "IOS"
                    fcm(auth, UUID.randomUUID(), "eAbCdEfGhIjKlMnOpQrS03", platform).andReturn().response.status
                }
            }
            requests.forEach { assertThat(it.get(10, TimeUnit.SECONDS)).isEqualTo(200) }
            assertThat(devices.count()).isEqualTo(1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `same account has one suspension job per authorized device and Android permission change cancels only its job`() {
        val member = member()
        val auth = sessionFor(member)
        val installation = UUID.randomUUID()
        register(auth, UUID.randomUUID(), "ABCD").expectSuccessEnvelope()
        fcm(auth, installation, "cAbCdEfGhIjKlMnOpQrS01").expectSuccessEnvelope()
        val androidId = devices.findAllByMemberId(member).single { it.installationId == installation }.id
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        fun enqueue() = TransactionTemplate(transactionManager).executeWithoutResult {
            writer.enqueueDetached(
                listOf(member), null, NotificationType.MEMBER_SUSPENDED, "suspension:360",
                "title", "body", mapOf("kind" to "MEMBER_SUSPENSION"), now
            )
        }
        enqueue()
        enqueue()
        assertThat(jobs.findAll()).hasSize(2).allMatch {
            it.expiresAt == now.plus(1, ChronoUnit.DAYS) && it.payload.eventId == it.id
        }
        fcm(auth, installation, "cAbCdEfGhIjKlMnOpQrS01", permission = "DENIED").expectSuccessEnvelope()
        val result = jobs.findAll()
        assertThat(result.single { it.deviceId == androidId }.status).isEqualTo(PushJobStatus.CANCELLED)
        assertThat(result.single { it.deviceId != androidId }.status).isEqualTo(PushJobStatus.PENDING)
    }

    @Test
    fun `iOS upgrade cancels legacy work and delayed legacy registration cannot displace a live FID`() {
        val owner = member()
        val auth = sessionFor(owner)
        val installation = UUID.randomUUID()
        register(auth, installation, "aabb").expectSuccessEnvelope()
        val device = devices.findAllByMemberId(owner).single()
        val bunch = create(owner).id
        fun enqueue() = jobs.saveAndFlush(testJob(
            UUID.randomUUID(), device.id, owner, UUID.fromString(auth.sessionId), bunch, Instant.now()
        ))
        val old = enqueue()
        val fid = "cAbCdEfGhIjKlMnOpQrS01"
        fcm(auth, installation, fid, "IOS", permission = "PROVISIONAL").expectSuccessEnvelope()
        assertThat(jobs.findById(old.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        val fresh = enqueue()
        fcm(auth, installation, fid, "IOS", permission = "PROVISIONAL").expectSuccessEnvelope()
        register(auth, installation, "bbcc").andExpect(status().isBadRequest)
        assertThat(jobs.findById(fresh.id).orElseThrow().status).isEqualTo(PushJobStatus.PENDING)
        val current = devices.findAllByMemberId(owner).single()
        assertThat(current.id).isEqualTo(device.id)
        assertThat(current.provider.name).isEqualTo("FCM_IOS")
        assertThat(cipher.decrypt(current.tokenCiphertext)).isEqualTo(fid)
        fcm(auth, installation, "dAbCdEfGhIjKlMnOpQrS02", "IOS").expectSuccessEnvelope()
        assertThat(jobs.findById(fresh.id).orElseThrow().status).isEqualTo(PushJobStatus.CANCELLED)
        logout(auth).expectEmptySuccess()
        assertThat(devices.findAllByMemberId(owner)).isEmpty()
    }

    private fun fcm(
        auth: Auth,
        id: UUID,
        token: String,
        platform: String = "ANDROID",
        environment: String = "SANDBOX",
        permission: String = "AUTHORIZED"
    ): ResultActions = mvc.perform(
        put("/api/v1/members/me/push-devices/$id/fcm")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(mapOf(
                "platform" to platform,
                "fid" to token,
                "environment" to environment,
                "authorizationStatus" to permission,
                "projectId" to "ignored"
            )))
    )

    private fun register(auth: Auth, installationId: UUID, token: String): ResultActions = mvc.perform(
        put("/api/v1/members/me/push-devices/$installationId")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                mapper.writeValueAsString(
                    mapOf(
                        "deviceToken" to token,
                        "environment" to "SANDBOX",
                        "authorizationStatus" to "AUTHORIZED"
                    )
                )
            )
    )

    private fun unregister(auth: Auth, installationId: UUID): ResultActions = mvc.perform(
        delete("/api/v1/members/me/push-devices/$installationId")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
    )

    private fun patchPreferences(auth: Auth, body: String): ResultActions = mvc.perform(
        patch("/api/v1/members/me/push-preferences")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body)
    )

    private fun getPreferences(auth: Auth): ResultActions = mvc.perform(
        get("/api/v1/members/me/push-preferences")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
    )

    private fun logout(auth: Auth): ResultActions = mvc.perform(
        post("/api/v1/auth/logout")
            .header(HttpHeaders.AUTHORIZATION, bearer(auth))
    )

    private fun sessionFor(memberId: Long): Auth {
        val pair = tokens.generateToken(memberId, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(
            sessionId,
            memberId,
            pair.refreshToken,
            tokens.getRefreshTokenValiditySeconds()
        )
        sessionIds += sessionId to memberId
        return Auth(memberId, pair.accessToken, sessionId)
    }

    private fun testJob(
        id: UUID,
        deviceId: Long,
        memberId: Long,
        sessionId: UUID,
        bunchId: Long,
        createdAt: Instant
    ): PushJob = PushJob(
        id = id,
        deviceId = deviceId,
        recipientMemberId = memberId,
        sessionId = sessionId,
        bunchId = bunchId,
        notificationId = null,
        dedupeKey = "push-device-http-test:$id",
        type = NotificationType.MEMBER_JOINED,
        payload = PushPayload(
            aps = PushAps(PushAlert("테스트 제목", "테스트 본문")),
            eventId = id,
            type = NotificationType.MEMBER_JOINED,
            target = mapOf("kind" to "BUNCH_HOME", "bunchId" to bunchId)
        ),
        availableAt = createdAt,
        expiresAt = createdAt.plus(1, ChronoUnit.HOURS),
        createdAt = createdAt
    )

    private fun dbType(table: String, column: String): String = jdbc.queryForObject(
        """
        SELECT data_type
        FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = ?
          AND column_name = ?
        """.trimIndent(),
        String::class.java,
        table,
        column
    )!!

    private fun bearer(auth: Auth): String = "Bearer ${auth.accessToken}"

    private fun ResultActions.expectSuccessEnvelope(): ResultActions =
        andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data").exists())
            .andExpect(jsonPath("$.error").isEmpty)

    private fun ResultActions.expectError(error: ErrorCode): ResultActions =
        andExpect(status().`is`(error.status))
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.data").isEmpty)
            .andExpect(jsonPath("$.error.code").value(error.code))
            .andExpect(jsonPath("$.error.message").value(error.messageKey))

    private fun ResultActions.expectEmptySuccess(): ResultActions =
        andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data").isEmpty)
            .andExpect(jsonPath("$.error").isEmpty)

    private data class Auth(
        val memberId: Long,
        val accessToken: String,
        val sessionId: String
    )
}
