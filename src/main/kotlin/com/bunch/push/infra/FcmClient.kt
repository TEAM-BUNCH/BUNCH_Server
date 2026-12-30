package com.bunch.push.infra

import com.bunch.push.domain.PushProvider
import com.fasterxml.jackson.databind.ObjectMapper
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Date
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

@Service
class FcmClient internal constructor(
    private val settings: PushFcmSettings,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val tokenEndpoint: URI,
    private val messagingEndpoint: URI
) {
    @Autowired
    constructor(settings: PushFcmSettings, mapper: ObjectMapper, clock: Clock) : this(
        settings, mapper, clock, URI.create(OAUTH_TOKEN_AUDIENCE), URI.create("https://fcm.googleapis.com")
    )

    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
    private var signingKey: PrivateKey? = null
    private var accessToken: String? = null
    private var refreshAt = Instant.MIN

    fun configured(): Boolean = settings.configured()

    fun send(attempt: PushAttempt, token: String): PushResponse {
        if (!configured() || attempt.environment.name != settings.environment || attempt.topic != settings.projectId) {
            return CONFIGURATION_FAILURE
        }
        if (attempt.provider !in PushProvider.FCM || token.isBlank()) return PushResponse(400, "InvalidAttempt")
        if (clock.instant() >= attempt.expiresAt) return PushResponse(400, "Expired")

        return try {
            val bearer = bearerToken()
            val now = clock.instant()
            if (now >= attempt.expiresAt) return PushResponse(400, "Expired")
            val endpoint = messagingEndpoint.resolve("/v1/projects/${settings.projectId}/messages:send")
            val request = HttpRequest.newBuilder(endpoint)
                .timeout(REQUEST_TIMEOUT)
                .header("authorization", "Bearer $bearer")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body(attempt, token, now)))
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() == 200) PushResponse(200, null) else failure(response)
        } catch (ex: TokenFailure) {
            ex.result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            PushResponse(503, "ConnectionFailure")
        } catch (_: IOException) {
            PushResponse(503, "ConnectionFailure")
        } catch (_: java.security.GeneralSecurityException) {
            CONFIGURATION_FAILURE
        } catch (_: IllegalArgumentException) {
            CONFIGURATION_FAILURE
        }
    }

    @Synchronized
    private fun bearerToken(): String {
        val now = clock.instant()
        accessToken?.takeIf { now < refreshAt }?.let { return it }
        val request = HttpRequest.newBuilder(tokenEndpoint)
            .timeout(REQUEST_TIMEOUT)
            .header("content-type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(serviceAccountAssertion(now))))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw TokenFailure(failure(response, oauth = true))
        val json = mapper.readTree(response.body())
        val value = json.path("access_token").textValue()?.takeIf { it.isNotBlank() }
            ?: throw TokenFailure(CONFIGURATION_FAILURE)
        refreshAt = now.plusSeconds(json.path("expires_in").asLong().coerceIn(0, 3600) - 60)
        accessToken = value
        return value
    }

    private fun serviceAccountAssertion(now: Instant): String {
        val key = signingKey ?: KeyFactory.getInstance("RSA").generatePrivate(
            PKCS8EncodedKeySpec(
                Base64.getDecoder().decode(settings.privateKey.filterNot(Char::isWhitespace))
            )
        ).also { signingKey = it }
        return Jwts.builder()
            .setIssuer(settings.clientEmail)
            .setAudience(OAUTH_TOKEN_AUDIENCE)
            .setIssuedAt(Date.from(now))
            .setExpiration(Date.from(now.plusSeconds(ASSERTION_LIFETIME_SECONDS)))
            .claim("scope", FCM_SCOPE)
            .signWith(key, SignatureAlgorithm.RS256)
            .compact()
    }

    private fun form(assertion: String): String = listOf(
        "grant_type" to JWT_BEARER_GRANT,
        "assertion" to assertion
    ).joinToString("&") { (key, value) ->
        "${URLEncoder.encode(key, StandardCharsets.UTF_8)}=${URLEncoder.encode(value, StandardCharsets.UTF_8)}"
    }

    private fun body(attempt: PushAttempt, token: String, now: Instant): ByteArray {
        val payload = attempt.payload
        val data = buildMap<String, String> {
            put("eventId", payload.eventId.toString())
            put("type", payload.type.name)
            put("target", mapper.writeValueAsString(payload.target))
            payload.notificationId?.let { put("notificationId", it.toString()) }
        }
        val message = linkedMapOf<String, Any>("fid" to token, "data" to data)
        when (attempt.provider) {
            PushProvider.FCM_ANDROID -> {
                message["notification"] = payload.aps.alert
                message["android"] = mapOf("ttl" to "${Duration.between(now, attempt.expiresAt).seconds}s")
            }
            PushProvider.FCM_IOS -> message["apns"] = mapOf(
                "headers" to mapOf(
                    "apns-push-type" to "alert",
                    "apns-priority" to "10",
                    "apns-expiration" to attempt.expiresAt.epochSecond.toString()
                ),
                "payload" to mapOf("aps" to payload.aps)
            )
            PushProvider.APNS -> error("APNs is not an FCM provider")
        }
        return mapper.writeValueAsBytes(mapOf("message" to message))
    }

    private fun failure(response: HttpResponse<String>, oauth: Boolean = false): PushResponse {
        val status = response.statusCode()
        if (status == 429 || status >= 500) {
            val retry = response.headers().firstValue("retry-after").orElse(null)?.let { value ->
                value.toLongOrNull()?.coerceIn(0, 86400)?.let(clock.instant()::plusSeconds)
                    ?: runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
                        .getOrNull()
            }
            return PushResponse(status, "TransientProviderFailure", retry)
        }
        if (oauth) return CONFIGURATION_FAILURE
        val code = runCatching {
            mapper.readTree(response.body()).path("error").path("details")
                .firstOrNull { it.path("@type").asText() == FCM_ERROR_TYPE }
                ?.path("errorCode")?.asText()
        }.getOrNull()
        val reason = when {
            status == 404 && code == "UNREGISTERED" -> "UNREGISTERED"
            status == 403 && code == "SENDER_ID_MISMATCH" -> "SENDER_ID_MISMATCH"
            status == 400 -> "INVALID_ARGUMENT"
            status == 401 || status == 403 || status == 404 -> "ProviderConfigurationFailure"
            else -> "ProviderRejected"
        }
        return PushResponse(status, reason)
    }

    private class TokenFailure(val result: PushResponse) : RuntimeException()

    private companion object {
        const val FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
        const val OAUTH_TOKEN_AUDIENCE = "https://oauth2.googleapis.com/token"
        const val JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer"
        const val ASSERTION_LIFETIME_SECONDS = 3600L
        const val FCM_ERROR_TYPE = "type.googleapis.com/google.firebase.fcm.v1.FcmError"
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)
        val CONFIGURATION_FAILURE = PushResponse(400, "ProviderConfigurationFailure")
    }
}
