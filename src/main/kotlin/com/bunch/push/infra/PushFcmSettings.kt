package com.bunch.push.infra

import com.bunch.push.domain.PushDeviceEnvironment
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

@Component
class PushFcmSettings(
    @Value("\${notification.push.fcm.enabled:false}")
    private val enabled: String,
    @Value("\${notification.push.fcm.environment:}")
    val environment: String,
    @Value("\${notification.push.fcm.project-id:}")
    val projectId: String,
    @Value("\${notification.push.fcm.client-email:}")
    val clientEmail: String,
    @Value("\${notification.push.fcm.private-key:}")
    val privateKey: String
) {
    fun configured(): Boolean = enabled == "true" &&
        PushDeviceEnvironment.entries.any { it.name == environment } &&
        projectId.matches(Regex("[a-z][a-z0-9-]{4,28}[a-z0-9]")) &&
        clientEmail.isNotBlank() && privateKey.isNotBlank()
}
