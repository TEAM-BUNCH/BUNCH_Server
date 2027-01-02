package com.bunch.push.infra

import com.bunch.push.domain.PushProvider
import com.bunch.push.domain.PushPayload
import com.bunch.push.domain.PushDeviceEnvironment
import java.time.Instant
import java.util.UUID

data class PushAttempt(
    val jobId: UUID,
    val attempt: Int,
    val deviceId: Long,
    val memberId: Long,
    val tokenHash: String,
    val registeredAt: Instant,
    val environment: PushDeviceEnvironment,
    val topic: String,
    val ciphertext: ByteArray,
    val payload: PushPayload,
    val expiresAt: Instant,
    val provider: PushProvider
)
