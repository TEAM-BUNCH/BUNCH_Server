package com.bunch.push.api.dto

import com.bunch.push.domain.PushAuthorizationStatus
import com.bunch.push.domain.PushCategory
import com.bunch.push.domain.PushDeviceEnvironment
import java.time.Instant
import java.util.UUID

data class PushDeviceResponse(
    val installationId: UUID,
    val environment: PushDeviceEnvironment,
    val authorizationStatus: PushAuthorizationStatus,
    val registeredAt: Instant
)

data class PushPreferenceResponse(
    val enabled: Boolean,
    val categories: Map<PushCategory, Boolean>
)
