package com.bunch.push

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import javax.sql.DataSource

@JdbcTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = ["spring.flyway.enabled=false"])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PushProviderMigrationIntegrationTest @Autowired constructor(private val dataSource: DataSource) {
    private val jdbc = JdbcTemplate(dataSource)

    @Test
    fun `V81 and V82 preserve legacy rows defaults old writes and enforces provider identity rules`() {
        val schema = "push_provider_" + UUID.randomUUID().toString().replace("-", "")
        try {
            assertThat(flyway(schema, "80").migrate().migrationsExecuted).isPositive()
            val memberId = jdbc.queryForObject(
                """INSERT INTO $schema.members(role, signup_status, account_status, nickname)
                    VALUES ('ROLE_USER', 'COMPLETED', 'ACTIVE', 'legacy-push') RETURNING id""",
                Long::class.java
            )!!
            val tokenHash = "a".repeat(64)
            val session = UUID.randomUUID()
            val oldInsert = """INSERT INTO $schema.push_devices
                (installation_id, member_id, session_id, environment, topic, token_ciphertext, token_hash,
                 authorization_status, registered_at)
                VALUES (?, ?, ?, 'SANDBOX', 'com.bunch.push.test', ?, ?, 'AUTHORIZED', CURRENT_TIMESTAMP)"""
            val deviceId = jdbc.queryForObject(
                "$oldInsert RETURNING id", Long::class.java, UUID.randomUUID(), memberId, session,
                byteArrayOf(1, 2, 3), tokenHash
            )!!
            val jobId = UUID.randomUUID()
            jdbc.update(
                """INSERT INTO $schema.push_jobs
                    (id, device_id, recipient_member_id, session_id, bunch_id, dedupe_key, type, payload,
                     available_at, expires_at, created_at)
                    VALUES (?, ?, ?, ?, 1, ?, 'MEMBER_JOINED', CAST(? AS jsonb),
                        CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day', CURRENT_TIMESTAMP)""",
                jobId, deviceId, memberId, session, "legacy-$jobId",
                """{"aps":{"alert":{"title":"가입","body":"내용"}},"eventId":"$jobId",
                    "target":{"kind":"MEMBERS","bunchId":1},"type":"MEMBER_JOINED"}"""
            )
            fun device() = jdbc.queryForObject(
                "SELECT (to_jsonb(d) - 'provider')::text FROM $schema.push_devices d WHERE id = ?",
                String::class.java, deviceId
            )
            fun job() = jdbc.queryForObject(
                "SELECT to_jsonb(j)::text FROM $schema.push_jobs j WHERE id = ? AND status = 'PENDING'",
                String::class.java, jobId
            )
            val beforeDevice = device()
            val beforeJob = job()

            val migration = flyway(schema, "81")
            assertThat(migration.migrate().migrationsExecuted).isEqualTo(1)
            val providerInsert = """INSERT INTO $schema.push_devices
                (installation_id, member_id, session_id, provider, environment, topic, token_ciphertext, token_hash,
                 authorization_status, registered_at)
                VALUES (?, ?, ?, ?, 'SANDBOX', 'com.bunch.push.test', ?, ?, 'AUTHORIZED', CURRENT_TIMESTAMP)"""
            fun insert(provider: String, hash: String) = jdbc.update(
                providerInsert, UUID.randomUUID(), memberId, UUID.randomUUID(), provider, byteArrayOf(5), hash
            )
            insert("FCM_FID", "e".repeat(64))
            val upgrade = flyway(schema, "82")
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1)
            upgrade.validate()
            assertThat(jdbc.queryForObject(
                "SELECT provider FROM $schema.push_devices WHERE token_hash = ?", String::class.java, "e".repeat(64)
            )).isEqualTo("FCM_ANDROID")
            assertThatThrownBy { insert("FCM_TOKEN", "f".repeat(64)) }
                .isInstanceOf(DataIntegrityViolationException::class.java)
            assertThat(upgrade.migrate().migrationsExecuted).isZero()
            assertThat(device()).isEqualTo(beforeDevice)
            assertThat(job()).isEqualTo(beforeJob)
            assertThat(jdbc.queryForObject(
                "SELECT provider FROM $schema.push_devices WHERE id = ?", String::class.java, deviceId
            )).isEqualTo("APNS")

            jdbc.update(oldInsert, UUID.randomUUID(), memberId, UUID.randomUUID(), byteArrayOf(4), "b".repeat(64))
            assertThat(jdbc.queryForObject(
                "SELECT provider FROM $schema.push_devices WHERE token_hash = ?", String::class.java, "b".repeat(64)
            )).isEqualTo("APNS")
            insert("FCM_ANDROID", tokenHash)
            assertThatThrownBy { insert("FCM_IOS", tokenHash) }
                .isInstanceOf(DataIntegrityViolationException::class.java)
            assertThatThrownBy {
                jdbc.update(oldInsert, UUID.randomUUID(), memberId, UUID.randomUUID(), byteArrayOf(7), tokenHash)
            }.isInstanceOf(DataIntegrityViolationException::class.java)
            insert("FCM_IOS", "c".repeat(64))
            assertThatThrownBy { insert("INVALID", "d".repeat(64)) }
                .isInstanceOf(DataIntegrityViolationException::class.java)
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    private fun flyway(schema: String, target: String): Flyway = Flyway.configure()
        .dataSource(dataSource).locations("classpath:db/migration").schemas(schema).defaultSchema(schema)
        .target(target).load()
}
