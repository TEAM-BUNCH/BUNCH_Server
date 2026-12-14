package com.bunch.bundle.api.support

import com.bunch.bundle.api.dto.BundleActor
import com.bunch.global.security.requireSessionId
import org.springframework.security.core.Authentication
import java.util.UUID

internal object BundleControllerSupport {
    fun userId(authentication: Authentication): Long = authentication.principal.toString().toLong()

    fun actor(authentication: Authentication): BundleActor =
        BundleActor(userId(authentication), authentication.requireSessionId())

    fun correlation(value: UUID?): String = (value ?: UUID.randomUUID()).toString()
}
