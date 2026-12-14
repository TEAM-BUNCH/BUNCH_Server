package com.bunch.global.config

import com.bunch.global.redis.AdminSessionRedisRepository
import com.bunch.global.security.AdminAccountCheck
import com.bunch.global.security.AdminAuthenticationFilter
import com.bunch.global.security.AdminSessionCookie
import com.bunch.global.security.CustomAccessDeniedHandler
import com.bunch.global.security.CustomAuthenticationEntryPoint
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.DispatcherType
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.UrlBasedCorsConfigurationSource

/**
 * The filter chain of BUNCH Admin. It is apart from the chain of the app, so an app token means nothing here and an
 * admin token means nothing there.
 */
@Configuration
class AdminSecurityConfig(
    private val sessions: AdminSessionRedisRepository,
    private val accounts: AdminAccountCheck,
    private val loggingFilter: MDCLoggingFilter,
    private val entryPoint: CustomAuthenticationEntryPoint,
    private val deniedHandler: CustomAccessDeniedHandler,
    private val objectMapper: ObjectMapper,
    private val sessionCookie: AdminSessionCookie,
    @Value("\${admin.cors.allowed-origins:http://localhost:5173}")
    private val corsAllowedOrigins: String
) {
    @Bean
    @Order(1)
    fun adminSecurityFilterChain(http: HttpSecurity): SecurityFilterChain {
        val adminFilter = AdminAuthenticationFilter(sessions, accounts, objectMapper, sessionCookie)

        http.securityMatcher("/api/v1/admin/**")
            .csrf { it.disable() }
            .formLogin { it.disable() }
            .httpBasic { it.disable() }
            .logout { it.disable() }
            .cors { it.configurationSource(adminCorsConfigurationSource()) }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .exceptionHandling {
                it.authenticationEntryPoint(entryPoint)
                    .accessDeniedHandler(deniedHandler)
            }
            .authorizeHttpRequests {
                it.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                it.requestMatchers(HttpMethod.POST, AdminAuthenticationFilter.LOGIN_PATH).permitAll()
                it.anyRequest().hasAuthority(AdminAuthenticationFilter.ADMIN_AUTHORITY)
            }
            .addFilterBefore(adminFilter, UsernamePasswordAuthenticationFilter::class.java)
            .addFilterBefore(loggingFilter, AdminAuthenticationFilter::class.java)

        return http.build()
    }

    private fun adminCorsConfigurationSource(): UrlBasedCorsConfigurationSource {
        val configuration = CorsConfiguration().apply {
            allowedOrigins = parseAllowedOrigins(corsAllowedOrigins)
            allowedMethods = listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf("*")
            // The session is a cookie, so the browser has to be allowed to send it. The origins are named, never `*`.
            allowCredentials = true
        }
        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration("/api/v1/admin/**", configuration)
        }
    }

    companion object {
        fun parseAllowedOrigins(raw: String): List<String> =
            raw.split(',')
                .map { it.trim().trimEnd('/') }
                .filter(String::isNotEmpty)
    }
}
