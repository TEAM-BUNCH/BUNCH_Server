package com.bunch.feed

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

@JdbcTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = ["spring.flyway.enabled=false"])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdvertisementPlaceHistoryMigrationIntegrationTest @Autowired constructor(
    private val dataSource: DataSource,
    @Value("\${spring.flyway.group:false}") private val group: Boolean
) {
    private val jdbc = JdbcTemplate(dataSource)

    @Test
    fun `V73 gives hides and shown places the place they had and keeps one row per place`() {
        val schema = "advertisement_place_" + UUID.randomUUID().toString().replace("-", "")
        try {
            flyway(schema, "72").migrate()
            val member = member(schema)
            val firstOfA = advertisement(schema, "a")
            val secondOfA = advertisement(schema, "a")
            val ofB = advertisement(schema, "b")
            jdbc.update(
                "INSERT INTO $schema.feed_advertisement_hides(member_id, advertisement_id) VALUES (?, ?)",
                member,
                firstOfA
            )
            // Two advertisements of place a were shown, one in the current round and one before it.
            view(schema, member, firstOfA, inCycle = false, order = 1)
            view(schema, member, secondOfA, inCycle = true, order = 5)
            view(schema, member, ofB, inCycle = true, order = 3)

            flyway(schema, "73").migrate()

            assertThat(
                jdbc.queryForMap(
                    "SELECT place_provider, place_external_id FROM $schema.feed_advertisement_hides"
                )
            ).containsEntry("place_provider", "kakao").containsEntry("place_external_id", "a")
            val views = jdbc.queryForList(
                """SELECT place_external_id, in_cycle, view_order FROM $schema.feed_advertisement_views
                    ORDER BY place_external_id"""
            )
            assertThat(views).hasSize(2)
            assertThat(views[0]).containsEntry("place_external_id", "a")
                .containsEntry("in_cycle", true).containsEntry("view_order", 5L)
            assertThat(views[1]).containsEntry("place_external_id", "b")
                .containsEntry("in_cycle", true).containsEntry("view_order", 3L)
            assertThat(
                jdbc.queryForList(
                    """SELECT column_name FROM information_schema.columns
                        WHERE table_schema = ? AND table_name = 'feed_advertisement_views'""",
                    String::class.java,
                    schema
                )
            ).doesNotContain("advertisement_id")
            assertThat(
                jdbc.queryForList(
                    """SELECT kcu.column_name FROM information_schema.table_constraints tc
                        JOIN information_schema.key_column_usage kcu
                            ON kcu.constraint_name = tc.constraint_name AND kcu.table_schema = tc.table_schema
                        WHERE tc.table_schema = ? AND tc.table_name = 'feed_advertisement_hides'
                            AND tc.constraint_type = 'PRIMARY KEY'""",
                    String::class.java,
                    schema
                )
            ).containsExactlyInAnyOrder("member_id", "advertisement_id", "place_provider", "place_external_id")
            // The place stays counted when its advertisement is deleted.
            jdbc.update("DELETE FROM $schema.feed_advertisements WHERE id IN (?, ?)", firstOfA, secondOfA)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM $schema.feed_advertisement_views", Long::class.java))
                .isEqualTo(2L)
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    @Test
    fun `failed V79 leaves V71 writable and retry preserves legacy hides`() {
        val schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "")
        try {
            flyway(schema, "71").migrate()
            val member = member(schema)
            val first = advertisement(schema, "first")
            val second = advertisement(schema, "second")
            fun legacyHide(id: Long) = jdbc.update(
                """INSERT INTO $schema.feed_advertisement_hides(member_id, advertisement_id, bunch_id)
                    VALUES (?, ?, NULL) ON CONFLICT DO NOTHING""", member, id
            )

            assertThat(legacyHide(first)).isOne()
            // A name collision fails the compatibility migration itself, after the V73 rewrite.
            jdbc.execute("CREATE FUNCTION $schema.fill_advertisement_hide_place() RETURNS int LANGUAGE sql AS 'SELECT 1'")
            assertThatThrownBy { flyway(schema).migrate() }
                .isInstanceOf(FlywayException::class.java).hasStackTraceContaining("V79__")
            assertThat(jdbc.queryForObject(
                "SELECT max(version::int) FROM $schema.flyway_schema_history", Int::class.java
            )).isEqualTo(71)
            assertThat(legacyHide(second)).isOne()
            jdbc.execute("DROP FUNCTION $schema.fill_advertisement_hide_place()")

            flyway(schema).migrate()
            assertThat(legacyHide(first)).isZero()
            assertThat(legacyHide(advertisement(schema, "third"))).isOne()
            assertThat(jdbc.queryForList(
                "SELECT place_external_id FROM $schema.feed_advertisement_hides", String::class.java
            )).containsExactlyInAnyOrder("first", "second", "third")
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    @Test
    fun `V78 upgrade fills only missing pairs and preserves constraint failures`() {
        val schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "")
        try {
            flyway(schema, "78").migrate()
            val member = member(schema)
            val ad = advertisement(schema, "original")
            val insert = """INSERT INTO $schema.feed_advertisement_hides
                (member_id, advertisement_id, place_provider, place_external_id)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING"""
            assertSqlState("23502") { jdbc.update(insert, member, ad, null, null) }
            jdbc.update(insert, member, ad, "kakao", "original")
            jdbc.update("UPDATE $schema.feed_advertisements SET place_external_id = 'moved' WHERE id = ?", ad)
            flyway(schema).migrate()
            assertThat(jdbc.update(insert, member, ad, "kakao", "original")).isZero()
            assertThat(jdbc.update(insert, member, ad, null, null)).isOne()
            assertThat(jdbc.queryForList(
                "SELECT place_external_id FROM $schema.feed_advertisement_hides", String::class.java
            )).containsExactlyInAnyOrder("original", "moved")
            assertSqlState("23502") { jdbc.update(insert, member, ad, "kakao", null) }
            assertSqlState("23502") { jdbc.update(insert, member, ad, null, "moved") }
            assertSqlState("23503") { jdbc.update(insert, member, -1, null, null) }
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    private fun assertSqlState(state: String, statement: () -> Unit) {
        val failure = assertThrows<DataIntegrityViolationException> { statement() }
        assertThat((failure.rootCause as SQLException).sqlState).isEqualTo(state)
    }

    private fun member(schema: String): Long = jdbc.queryForObject(
        """INSERT INTO $schema.members(role,signup_status,account_status,nickname)
            VALUES ('ROLE_USER','COMPLETED','ACTIVE','migration member') RETURNING id""",
        Long::class.java
    )!!

    private fun advertisement(schema: String, externalId: String): Long = jdbc.queryForObject(
        """INSERT INTO $schema.feed_advertisements
            (name, introduction, photo_url, place_provider, place_external_id, place_name, place_address)
            VALUES ('공방', '소개', 'https://example.com/photo.jpg', 'kakao', ?, '장소', '주소') RETURNING id""",
        Long::class.java,
        externalId
    )!!

    private fun view(schema: String, member: Long, advertisement: Long, inCycle: Boolean, order: Long) {
        jdbc.update(
            """INSERT INTO $schema.feed_advertisement_views(member_id, advertisement_id, in_cycle, view_order)
                VALUES (?, ?, ?, ?)""",
            member,
            advertisement,
            inCycle,
            order
        )
    }

    private fun flyway(schema: String, target: String = "latest"): Flyway = Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration")
        .schemas(schema)
        .defaultSchema(schema)
        .group(group)
        .target(target)
        .load()
}
