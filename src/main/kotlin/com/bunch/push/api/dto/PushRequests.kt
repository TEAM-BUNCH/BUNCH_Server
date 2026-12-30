package com.bunch.push.api.dto

import com.bunch.push.domain.PushAuthorizationStatus
import com.bunch.push.domain.PushDeviceEnvironment
import com.fasterxml.jackson.databind.annotation.JsonDeserialize

data class PushDeviceRegistrationRequest(
    val deviceToken: String,
    val environment: PushDeviceEnvironment,
    val authorizationStatus: PushAuthorizationStatus
)

data class AndroidPushDeviceRequest(
    val provider: String,
    val deviceToken: String,
    val environment: PushDeviceEnvironment,
    val authorizationStatus: PushAuthorizationStatus
)

data class PushPreferencePatchRequest(
    @field:JsonDeserialize(using = PushBooleanDeserializer::class)
    val enabled: Boolean? = null,
    @field:JsonDeserialize(contentUsing = PushBooleanDeserializer::class)
    val categories: Map<String, Boolean>? = null
)
