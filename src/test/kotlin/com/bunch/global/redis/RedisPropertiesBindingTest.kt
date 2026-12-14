package com.bunch.global.redis

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.data.redis.RedisProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.connection.RedisPassword

class RedisPropertiesBindingTest {
    private val loader = YamlPropertySourceLoader()

    @Test
    fun `default configuration keeps optional empty redis password and tls disabled`() {
        val env = environment(profile = null)
        val properties = Binder.get(env)
            .bind("spring.data.redis", RedisProperties::class.java)
            .get()

        assertThat(properties.host).isEqualTo("localhost")
        assertThat(properties.port).isEqualTo(6379)
        assertThat(properties.password).isEmpty()
        assertThat(RedisPassword.of(properties.password)).isEqualTo(RedisPassword.none())
        assertThat(properties.ssl.isEnabled).isFalse()
    }

    @Test
    fun `default configuration binds redis password and tls when provided`() {
        val env = environment(
            profile = null,
            overrides = mapOf(
                "REDIS_HOST" to "10.0.0.20",
                "REDIS_PORT" to "6380",
                "REDIS_PASSWORD" to "local-secret",
                "REDIS_SSL_ENABLED" to "true"
            )
        )
        val properties = Binder.get(env)
            .bind("spring.data.redis", RedisProperties::class.java)
            .get()

        assertThat(properties.host).isEqualTo("10.0.0.20")
        assertThat(properties.port).isEqualTo(6380)
        assertThat(properties.password).isEqualTo("local-secret")
        assertThat(RedisPassword.of(properties.password)).isEqualTo(RedisPassword.of("local-secret"))
        assertThat(properties.ssl.isEnabled).isTrue()
    }

    @Test
    fun `prod configuration allows optional empty password while binding explicit credentials and tls`() {
        val withoutPassword = environment(
            profile = "prod",
            overrides = mapOf(
                "REDIS_HOST" to "10.0.0.20",
                "REDIS_PORT" to "6379"
            )
        )
        val fallbackProps = Binder.get(withoutPassword)
            .bind("spring.data.redis", RedisProperties::class.java)
            .get()

        assertThat(fallbackProps.host).isEqualTo("10.0.0.20")
        assertThat(fallbackProps.port).isEqualTo(6379)
        assertThat(fallbackProps.password).isEmpty()
        assertThat(RedisPassword.of(fallbackProps.password)).isEqualTo(RedisPassword.none())
        assertThat(fallbackProps.ssl.isEnabled).isFalse()

        val withPassword = environment(
            profile = "prod",
            overrides = mapOf(
                "REDIS_HOST" to "prod-redis.internal",
                "REDIS_PORT" to "6379",
                "REDIS_PASSWORD" to "prod-secret",
                "REDIS_SSL_ENABLED" to "true"
            )
        )
        val prodProps = Binder.get(withPassword)
            .bind("spring.data.redis", RedisProperties::class.java)
            .get()

        assertThat(prodProps.host).isEqualTo("prod-redis.internal")
        assertThat(prodProps.port).isEqualTo(6379)
        assertThat(prodProps.password).isEqualTo("prod-secret")
        assertThat(RedisPassword.of(prodProps.password)).isEqualTo(RedisPassword.of("prod-secret"))
        assertThat(prodProps.ssl.isEnabled).isTrue()
    }

    @Test
    fun `prod configuration requires explicit database and redis host and port`() {
        val env = environment(profile = "prod")

        listOf(
            "spring.datasource.url",
            "spring.datasource.username",
            "spring.datasource.password",
            "spring.data.redis.host",
            "spring.data.redis.port"
        ).forEach { key ->
            assertThatThrownBy { env.getRequiredProperty(key) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    private fun environment(
        profile: String?,
        overrides: Map<String, Any> = emptyMap()
    ): StandardEnvironment {
        val env = StandardEnvironment().apply {
            propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
            propertySources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)
            propertySources.addLast(MapPropertySource("test-overrides", overrides))
        }

        if (profile != null) {
            loader.load("application-$profile", ClassPathResource("application-$profile.yml"))
                .forEach { env.propertySources.addLast(it) }
        }
        loader.load("application", ClassPathResource("application.yml"))
            .forEach { env.propertySources.addLast(it) }

        return env
    }
}
