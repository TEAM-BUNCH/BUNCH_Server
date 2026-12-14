package com.bunch.feed.domain

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/** The performance of the registered spots as it was last worked out (admin specification 9.4.4, 9.4.13). */
@Repository
class SpotMetricsRepository(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /**
     * Works out the numbers of every spot again. A bunch counts once: for a kok while a place kok-ed from the spot is
     * still there, for hiding when one of its members hid the card while looking at it.
     */
    fun aggregate(now: Instant): Int = jdbc.update(
        """INSERT INTO spot_metrics (advertisement_id, impressions, kok_bunches, clicks, hidden_bunches,
                aggregated_at)
            SELECT a.id,
                COALESCE(c.impressions, 0),
                (SELECT count(DISTINCT p.bunch_id) FROM pinned_places p
                    WHERE p.source_advertisement_id = a.id),
                COALESCE(c.clicks, 0),
                (SELECT count(DISTINCT h.bunch_id) FROM feed_advertisement_hides h
                    WHERE h.advertisement_id = a.id),
                :now
            FROM feed_advertisements a
            LEFT JOIN spot_counters c ON c.advertisement_id = a.id
            ON CONFLICT (advertisement_id) DO UPDATE SET impressions = EXCLUDED.impressions,
                kok_bunches = EXCLUDED.kok_bunches, clicks = EXCLUDED.clicks,
                hidden_bunches = EXCLUDED.hidden_bunches, aggregated_at = EXCLUDED.aggregated_at""",
        MapSqlParameterSource("now", Timestamp.from(now))
    )

    /** Null for a spot that was registered after the last time. */
    fun find(spotId: Long): SpotMetricsRow? = jdbc.query(
        "SELECT * FROM spot_metrics WHERE advertisement_id = :spotId",
        MapSqlParameterSource("spotId", spotId)
    ) { row, _ ->
        SpotMetricsRow(
            impressions = row.getLong("impressions"),
            kokBunches = row.getLong("kok_bunches"),
            clicks = row.getLong("clicks"),
            hiddenBunches = row.getLong("hidden_bunches"),
            aggregatedAt = row.getTimestamp("aggregated_at").toInstant()
        )
    }.singleOrNull()
}
