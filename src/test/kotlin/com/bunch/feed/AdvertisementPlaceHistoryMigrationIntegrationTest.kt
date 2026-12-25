package com.bunch.feed

import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest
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
class AdvertisementPlaceHistoryMigrationIntegrationTest @Autowired constructor(
    private val dataSource: DataSource
) {
    private val jdbc = JdbcTemplate(dataSource)

    @Test
    fun `V73 gives hides and shown places the place they had and keeps one row per place`() {
        val schema = "advertisement_place_" + UUID.randomUUID().toString().replace("-", "")
        try {
            flyway(schema, "72").migrate()
            val member = jdbc.queryForObject(
                """INSERT INTO $schema.members(role,signup_status,account_status,nickname)
                    VALUES ('ROLE_USER','COMPLETED','ACTIVE','migration member') RETURNING id""",
                Long::class.java
            )!!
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

    private fun flyway(schema: String, target: String): Flyway = Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration")
        .schemas(schema)
        .defaultSchema(schema)
        .target(target)
        .load()
}
