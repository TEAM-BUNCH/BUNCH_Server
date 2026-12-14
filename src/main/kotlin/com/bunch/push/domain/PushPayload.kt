package com.bunch.push.domain

import com.bunch.notification.domain.NotificationType
import java.util.UUID

data class PushPayload(
    val aps: PushAps,
    val eventId: UUID,
    val type: NotificationType,
    val target: Map<String, Any?>,
    val notificationId: Long? = null
)
