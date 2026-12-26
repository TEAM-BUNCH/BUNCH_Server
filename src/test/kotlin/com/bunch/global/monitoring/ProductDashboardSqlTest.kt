package com.bunch.global.monitoring

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.nio.file.Files
import java.nio.file.Path

@SpringBootTest
@ActiveProfiles("test")
class ProductDashboardSqlTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    @Test
    fun `product dashboard SQL queries are read-only and execute against Flyway schema`() {
        val dashboardPath = Path.of("deploy/monitoring/grafana/dashboards/bunch-product.json")
        assertThat(dashboardPath).exists()

        val root = objectMapper.readTree(Files.readString(dashboardPath))
        assertThat(root.path("uid").asText()).isEqualTo("bunch-product")

        val panels = root.path("panels")
        assertThat(panels.size()).isGreaterThanOrEqualTo(24)

        val timeFilterRegex = Regex("\\\$__timeFilter\\(([^)]+)\\)")
        val seenIds = mutableSetOf<Int>()
        var dataPanelCount = 0
        var sqlCount = 0

        for (panel in panels) {
            val panelId = panel.path("id").asInt()
            val panelTitle = panel.path("title").asText()
            assertThat(seenIds.add(panelId))
                .describedAs("duplicate panel id %s (%s)", panelId, panelTitle)
                .isTrue()

            if (panel.path("type").asText() == "row") {
                continue
            }
            dataPanelCount++
            assertThat(panel.path("datasource").path("uid").asText())
                .describedAs("panel %s (%s) datasource uid", panelId, panelTitle)
                .isEqualTo("postgres")

            val targets = panel.path("targets")
            assertThat(targets.size())
                .describedAs("panel %s (%s) targets", panelId, panelTitle)
                .isGreaterThan(0)

            for (target in targets) {
                val rawSql = target.path("rawSql").asText().trim()
                assertThat(rawSql)
                    .describedAs("panel %s (%s) rawSql", panelId, panelTitle)
                    .isNotBlank()

                val normalized = rawSql.uppercase()
                assertThat(normalized.startsWith("SELECT") || normalized.startsWith("WITH"))
                    .describedAs("panel %s (%s) must start with SELECT or WITH", panelId, panelTitle)
                    .isTrue()

                val executableSql = timeFilterRegex.replace(rawSql) { match ->
                    val column = match.groupValues[1].trim()
                    "($column BETWEEN NOW() - INTERVAL '30 days' AND NOW())"
                }.removeSuffix(";")

                assertThat(executableSql).doesNotContain(";")
                assertThat(executableSql).doesNotContain("\$__")

                val rows = jdbc.queryForList(executableSql)
                assertThat(rows).isNotNull()
                sqlCount++
            }
        }

        assertThat(dataPanelCount).isGreaterThanOrEqualTo(24)
        assertThat(sqlCount).isGreaterThanOrEqualTo(28)
    }
}
