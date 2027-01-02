package com.bunch.push.application

import com.bunch.bunch.domain.BunchRepository
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.notification.domain.Notification
import com.bunch.notification.domain.NotificationType
import com.bunch.notification.domain.NotificationTarget
import com.bunch.push.domain.PushAlert
import com.bunch.push.domain.PushAps
import com.bunch.push.domain.PushPayload
import com.bunch.push.domain.PushProvider
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.regex.Pattern

@Component
class PushPayloadFactory(
    private val bunches: BunchRepository,
    private val mapper: ObjectMapper
) {
    fun forNotification(
        jobId: UUID,
        notification: Notification,
        titleSnapshot: String? = null
    ): PushPayload {
        val title = titleSnapshot ?: run {
            val bunch = bunches.findById(notification.bunchId).orElseThrow {
                BusinessException(ErrorCode.RESOURCE_NOT_FOUND)
            }
            "[${bunch.name}] ${notification.title}"
        }
        return fit(
            jobId,
            notification.type,
            title,
            notification.body,
            targetMap(notification.target),
            notification.id
        )
    }

    fun forDetached(
        jobId: UUID,
        type: NotificationType,
        title: String,
        body: String,
        target: NotificationTarget
    ): PushPayload = forDetached(jobId, type, title, body, targetMap(target))

    fun forDetached(
        jobId: UUID,
        type: NotificationType,
        title: String,
        body: String,
        target: Map<String, Any?>
    ): PushPayload = fit(jobId, type, title, body, target)

    private fun fit(
        jobId: UUID,
        type: NotificationType,
        title: String,
        body: String,
        target: Map<String, Any?>,
        notificationId: Long? = null
    ): PushPayload {
        val initialBody = if (type == NotificationType.SOCIAL_COMMENT_CREATED) {
            limitGraphemes(body.replace(Regex("[\\r\\n]+"), " "), COMMENT_BODY_LIMIT)
        } else {
            body
        }
        return fitForDelivery(payload(jobId, type, title, initialBody, target, notificationId))
    }

    fun fitForDelivery(payload: PushPayload, provider: PushProvider = PushProvider.APNS): PushPayload {
        // FCM flattens string data alongside aps. Measure the escaped target once, outside the shortening loop.
        val data = if (provider == PushProvider.FCM_IOS) payload.fcmData(mapper) else null
        var candidate = payload
        while (true) {
            val wire: Any = if (data == null) candidate else data + ("aps" to candidate.aps)
            if (mapper.writeValueAsBytes(wire).size <= MAX_PAYLOAD_BYTES) return candidate
            val alert = candidate.aps.alert
            if (alert.body.isEmpty()) throw BusinessException(ErrorCode.INVALID_INPUT)
            candidate = payload.copy(aps = payload.aps.copy(alert = alert.copy(body = shorten(alert.body))))
        }
    }

    private fun payload(
        jobId: UUID,
        type: NotificationType,
        title: String,
        body: String,
        target: Map<String, Any?>,
        notificationId: Long?
    ) = PushPayload(
        aps = PushAps(alert = PushAlert(title = title, body = body)),
        eventId = jobId,
        type = type,
        target = target,
        notificationId = notificationId
    )

    private fun targetMap(target: NotificationTarget): Map<String, Any?> = buildMap {
        put("kind", target.kind)
        put("bunchId", target.bunchId)
        target.bundleId?.let { put("bundleId", it) }
        target.noticeId?.let { put("noticeId", it) }
        target.targetBunchId?.let { put("targetBunchId", it) }
        target.sourceBunchId?.let { put("sourceBunchId", it) }
        target.commentId?.let { put("commentId", it) }
        put("parentCommentId", target.parentCommentId)
    }

    private fun shorten(value: String): String {
        val graphemes = graphemes(value)
        if (graphemes.size <= 1) return ""
        val keep = (graphemes.size - 2).coerceAtLeast(0)
        return graphemes.take(keep).joinToString("") + "…"
    }

    private fun limitGraphemes(value: String, limit: Int): String {
        val graphemes = graphemes(value)
        return if (graphemes.size <= limit) value else graphemes.take(limit).joinToString("") + "…"
    }

    private fun graphemes(value: String): List<String> =
        GRAPHEME.matcher(value).results().map { it.group() }.toList()

    private companion object {
        const val MAX_PAYLOAD_BYTES = 4096
        const val COMMENT_BODY_LIMIT = 50
        val GRAPHEME: Pattern = Pattern.compile("\\X")
    }
}

internal fun PushPayload.fcmData(mapper: ObjectMapper): Map<String, String> = buildMap {
    put("eventId", eventId.toString())
    put("type", type.name)
    put("target", mapper.writeValueAsString(target))
    notificationId?.let { put("notificationId", it.toString()) }
}
