package com.bunch.bunch.infra

import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/** Puts the rules of a suspended bunch before the app APIs that use a bunch; the admin APIs are not among them. */
@Configuration
class BunchSuspensionWebConfig(private val suspension: BunchSuspensionInterceptor) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(suspension).addPathPatterns(
            "/api/v1/bunches/**",
            "/api/v1/bundles/**",
            "/api/v1/pinned-places/**",
            "/api/v1/feed/advertisements/**"
        )
    }
}
