package com.bunch.push

import com.bunch.bunch.domain.BunchRepository
import com.bunch.push.application.PushPayloadFactory
import com.bunch.notification.domain.NotificationType
import com.bunch.push.domain.PushAlert
import com.bunch.push.domain.PushAps
import com.bunch.push.domain.PushDeviceEnvironment
import com.bunch.push.domain.PushPayload
import com.bunch.push.domain.PushProvider
import com.bunch.push.infra.FcmClient
import com.bunch.push.infra.PushAttempt
import com.bunch.push.infra.PushFcmSettings
import com.bunch.push.infra.PushResponse
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.jsonwebtoken.Jwts
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyPair
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.net.URI
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicReference

class FcmClientTest {
    @Test
    fun `exchanges service account JWT and sends Android FID payload with string data`() = fixture { f ->
        val attempt = f.attempt(PushProvider.FCM_ANDROID, notificationId = 42)

        val result = f.client.send(attempt, "registration-token")

        assertThat(result.status).isEqualTo(200)
        assertThat(result.reason).isNull()

        val oauth = f.oauthRequests.remove()
        assertThat(oauth.path).isEqualTo("/token")
        assertThat(oauth.headers["Content-type"]).containsExactly("application/x-www-form-urlencoded")
        val form = parseForm(oauth.body.toString(Charsets.UTF_8))
        assertThat(form["grant_type"]).isEqualTo("urn:ietf:params:oauth:grant-type:jwt-bearer")
        val assertion = Jwts.parserBuilder()
            .setSigningKey(f.keys.public)
            .setClock { java.util.Date.from(f.now) }
            .build()
            .parseClaimsJws(form.getValue("assertion"))
        assertThat(assertion.body.issuer).isEqualTo("sender@example.iam.gserviceaccount.com")
        assertThat(assertion.body.audience).isEqualTo("https://oauth2.googleapis.com/token")
        assertThat(assertion.body["scope"]).isEqualTo("https://www.googleapis.com/auth/firebase.messaging")
        assertThat(assertion.body.expiration.toInstant()).isEqualTo(f.now.plusSeconds(3600))

        val send = f.sendRequests.remove()
        assertThat(send.path).isEqualTo("/v1/projects/test-project/messages:send")
        assertThat(send.headers["Authorization"]).containsExactly("Bearer oauth-token")
        assertThat(send.headers["Content-type"]).containsExactly("application/json")
        val message = f.mapper.readTree(send.body).path("message")
        assertThat(message.path("fid").asText()).isEqualTo("registration-token")
        assertThat(message.has("token")).isFalse()
        assertThat(message.has("apns")).isFalse()
        assertThat(message.path("notification").path("title").asText()).isEqualTo("제목")
        assertThat(message.path("notification").path("body").asText()).isEqualTo("내용")
        assertThat(message.path("android").path("ttl").asText()).isEqualTo("86400s")
        assertThat(message.path("data").all { it.isTextual }).isTrue()
        assertThat(message.path("data").path("eventId").asText()).isEqualTo(attempt.payload.eventId.toString())
        assertThat(message.path("data").path("type").asText()).isEqualTo(NotificationType.MEMBER_JOINED.name)
        assertThat(message.path("data").path("notificationId").asText()).isEqualTo("42")
        assertThat(f.mapper.readTree(message.path("data").path("target").asText()).path("bunchId").asLong())
            .isEqualTo(7)
    }

    @Test
    fun `iOS FID carries one alert original sound absolute expiry and string deep link data`() = fixture { f ->
        val attempt = f.attempt(PushProvider.FCM_IOS, notificationId = 801)
        assertThat(f.client.send(attempt, "cAbCdEfGhIjKlMnOpQrS01").status).isEqualTo(200)
        val message = f.mapper.readTree(f.sendRequests.remove().body).path("message")
        assertThat(message.has("android")).isFalse()
        assertThat(message.has("notification")).isFalse()
        assertThat(message.at("/apns/headers/apns-expiration").asText()).isEqualTo(attempt.expiresAt.epochSecond.toString())
        assertThat(message.at("/apns/headers/apns-push-type").asText()).isEqualTo("alert")
        val aps = message.at("/apns/payload/aps")
        assertThat(aps).isEqualTo(f.mapper.valueToTree<JsonNode>(attempt.payload.aps))
        assertThat(aps.has("badge")).isFalse()
        assertThat(message.path("data").all { it.isTextual }).isTrue()
        assertThat(message.at("/data/eventId").asText()).isEqualTo(attempt.jobId.toString())
        assertThat(message.at("/data/notificationId").asText()).isEqualTo("801")
        assertThat(f.mapper.readTree(message.at("/data/target").asText()).path("bunchId").asLong()).isEqualTo(7)
    }

    @Test
    fun `iOS fits escaped target and merged data at the APNs boundary without changing the link`() = fixture { f ->
        val factory = PushPayloadFactory(org.mockito.Mockito.mock(BunchRepository::class.java), f.mapper)
        val attempt = f.attempt(PushProvider.FCM_IOS, notificationId = 801)
        val payload = attempt.payload.copy(
            target = attempt.payload.target + ("escaped" to "한글\\\"".repeat(8))
        )
        val alert = payload.aps.alert
        val padding = 4096 - f.mapper.writeValueAsBytes(payload).size
        val original = payload.copy(aps = payload.aps.copy(alert = alert.copy(body = alert.body + "a".repeat(padding))))
        assertThat(f.mapper.writeValueAsBytes(original)).hasSize(4096)
        assertThat(factory.fitForDelivery(original)).isEqualTo(original)
        val fitted = factory.fitForDelivery(original, PushProvider.FCM_IOS)
        assertThat(fitted.aps.alert.body).endsWith("…")
        f.client.send(attempt.copy(payload = fitted), "cAbCdEfGhIjKlMnOpQrS01")
        val message = f.mapper.readTree(f.sendRequests.remove().body).path("message")
        val merged = message.at("/apns/payload").deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        message.path("data").properties().forEach { (key, value) -> merged.set<JsonNode>(key, value) }
        assertThat(f.mapper.writeValueAsBytes(merged)).hasSize(4096)
        assertThat(merged.path("notificationId").asText()).isEqualTo("801")
        assertThat(merged.path("eventId").asText()).isEqualTo(original.eventId.toString())
        assertThat(f.mapper.readTree(merged.path("target").asText())).isEqualTo(f.mapper.valueToTree<JsonNode>(payload.target))
    }

    @Test
    fun `uses message fid and maps only typed 404 unregistered`() = fixture { f ->
        f.sendStatus.set(404)
        f.sendBody.set(
            """
            {
              "error": {
                "code": 404,
                "status": "NOT_FOUND",
                "details": [{
                  "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
                  "errorCode": "UNREGISTERED"
                }]
              }
            }
            """.trimIndent()
        )

        val result = f.client.send(f.attempt(PushProvider.FCM_IOS), "current-fid")

        assertThat(result.status).isEqualTo(404)
        assertThat(result.reason).isEqualTo("UNREGISTERED")
        val message = f.mapper.readTree(f.sendRequests.remove().body).path("message")
        assertThat(message.path("fid").asText()).isEqualTo("current-fid")
        assertThat(message.has("token")).isFalse()
        assertThat(message.path("data").has("notificationId")).isFalse()
    }

    @Test
    fun `keeps transient responses safe and honors retry after`() = fixture { f ->
        f.sendStatus.set(429)
        f.sendBody.set("""{"error":{"status":"QUOTA_EXCEEDED","message":"secret"}}""")
        f.retryAfter.set("120")

        val result = f.client.send(f.attempt(PushProvider.FCM_ANDROID), "registration-token")

        assertThat(result.status).isEqualTo(429)
        assertThat(result.reason).isEqualTo("TransientProviderFailure")
        assertThat(result.retryAfter).isEqualTo(f.now.plusSeconds(120))
    }

    @Test
    fun `rejects mismatched environment or project before making HTTP calls`() = fixture { f ->
        val wrongEnvironment = f.attempt(PushProvider.FCM_ANDROID).copy(environment = PushDeviceEnvironment.PRODUCTION)
        val wrongProject = f.attempt(PushProvider.FCM_ANDROID).copy(topic = "another-project")

        assertThat(f.client.send(wrongEnvironment, "registration-token"))
            .isEqualTo(PushResponse(400, "ProviderConfigurationFailure"))
        assertThat(f.client.send(wrongProject, "registration-token"))
            .isEqualTo(PushResponse(400, "ProviderConfigurationFailure"))
        assertThat(f.oauthRequests).isEmpty()
        assertThat(f.sendRequests).isEmpty()
    }

    @Test
    fun `rejects invalid payload and sender without invalidating the device and reuses OAuth`() = fixture { f ->
        val attempt = f.attempt(PushProvider.FCM_ANDROID)
        fun send(status: Int, code: String): PushResponse {
            f.sendStatus.set(status)
            f.sendBody.set(
                """{"error":{"details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError",
                    "errorCode":"$code"}]}}"""
            )
            return f.client.send(attempt, "registration-token")
        }
        assertThat(send(400, "INVALID_ARGUMENT").reason).isEqualTo("INVALID_ARGUMENT")
        assertThat(send(403, "SENDER_ID_MISMATCH").reason).isEqualTo("SENDER_ID_MISMATCH")
        assertThat(send(404, "NOT_FOUND").reason).isEqualTo("ProviderConfigurationFailure")
        assertThat(send(401, "UNREGISTERED").reason).isEqualTo("ProviderConfigurationFailure")
        f.retryAfter.set("Wed, 30 Dec 2026 01:00:00 GMT")
        assertThat(send(503, "UNAVAILABLE").retryAfter).isEqualTo(f.now.plusSeconds(3600))
        assertThat(f.oauthRequests).hasSize(1)
    }

    @Test
    fun `missing credentials expired jobs and OAuth errors never reach messaging`() = fixture { f ->
        val attempt = f.attempt(PushProvider.FCM_ANDROID)
        val incomplete = PushFcmSettings("true", "SANDBOX", "test-project", "", "")
        assertThat(incomplete.configured()).isFalse()
        assertThat(f.client.send(attempt.copy(expiresAt = f.now), "expired").reason).isEqualTo("Expired")
        assertThat(f.oauthRequests).isEmpty()
        f.oauthStatus.set(403)
        assertThat(f.client.send(attempt, "token").reason).isEqualTo("ProviderConfigurationFailure")
        f.oauthStatus.set(503)
        assertThat(f.client.send(attempt, "token").status).isEqualTo(503)
        assertThat(f.sendRequests).isEmpty()
    }

    private fun fixture(test: (Fixture) -> Unit) {
        val fixture = Fixture()
        try {
            test(fixture)
        } finally {
            fixture.server.stop(0)
        }
    }

    private class Fixture {
        val mapper = ObjectMapper().findAndRegisterModules()
        val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = Instant.parse("2026-12-30T00:00:00Z")
        val oauthRequests = LinkedBlockingQueue<CapturedRequest>()
        val sendRequests = LinkedBlockingQueue<CapturedRequest>()
        val oauthStatus = AtomicReference(200)
        val sendStatus = AtomicReference(200)
        val sendBody = AtomicReference("{}")
        val retryAfter = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/token") { exchange ->
                oauthRequests.add(capture(exchange))
                respond(exchange, oauthStatus.get(), """{"access_token":"oauth-token","expires_in":3600,"token_type":"Bearer"}""")
            }
            createContext("/v1/projects/test-project/messages:send") { exchange ->
                sendRequests.add(capture(exchange))
                retryAfter.get()?.let { exchange.responseHeaders.add("retry-after", it) }
                respond(exchange, sendStatus.get(), sendBody.get())
            }
            start()
        }
        private val clock = Clock.fixed(now, ZoneOffset.UTC)
        private val settings = PushFcmSettings(
            "true",
            "SANDBOX",
            "test-project",
            "sender@example.iam.gserviceaccount.com",
            Base64.getEncoder().encodeToString(keys.private.encoded)
        )
        private val base = "http://127.0.0.1:${server.address.port}"
        val client = FcmClient(
            settings,
            mapper,
            clock,
            URI.create("$base/token"),
            URI.create(base)
        )

        fun attempt(provider: PushProvider, notificationId: Long? = null): PushAttempt {
            val eventId = UUID.fromString("11111111-1111-1111-1111-111111111111")
            return PushAttempt(
                eventId,
                1,
                7,
                9,
                "hash",
                now,
                PushDeviceEnvironment.SANDBOX,
                "test-project",
                byteArrayOf(1),
                PushPayload(
                    PushAps(PushAlert("제목", "내용")),
                    eventId,
                    NotificationType.MEMBER_JOINED,
                    mapOf("kind" to "MEMBERS", "bunchId" to 7, "parentCommentId" to null),
                    notificationId
                ),
                now.plus(Duration.ofHours(24)),
                provider
            )
        }

        private fun capture(exchange: HttpExchange): CapturedRequest =
            CapturedRequest(exchange.requestURI.path, exchange.requestHeaders, exchange.requestBody.readBytes())

        private fun respond(exchange: HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private fun parseForm(body: String): Map<String, String> = body.split('&').associate {
        val (key, value) = it.split('=', limit = 2)
        java.net.URLDecoder.decode(key, Charsets.UTF_8) to java.net.URLDecoder.decode(value, Charsets.UTF_8)
    }

    private data class CapturedRequest(
        val path: String,
        val headers: Map<String, List<String>>,
        val body: ByteArray
    )
}
