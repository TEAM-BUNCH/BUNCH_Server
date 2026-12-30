package com.bunch.feed.domain

import com.bunch.place.domain.PlaceDetails
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Date
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate

/** The spots as BUNCH Admin writes them: the registered ones are feed advertisements, the saved ones are apart. */
@Repository
class SpotRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    private val mapper: ObjectMapper
) {
    fun nextId(): Long = requireNotNull(
        jdbc.queryForObject(
            "SELECT nextval(pg_get_serial_sequence('feed_advertisements', 'id'))",
            MapSqlParameterSource(),
            Long::class.java
        )
    )

    fun findRegistered(
        id: Long,
        lock: Boolean = false
    ): RegisteredSpotRow? = jdbc.query(
        """SELECT s.*, a.object_key FROM feed_advertisements s
            LEFT JOIN image_assets a ON a.id = s.photo_asset_id
            WHERE s.id = :id""" + if (lock) " FOR UPDATE OF s" else "",
        MapSqlParameterSource("id", id)
    ) { row, _ -> registered(row) }.singleOrNull()

    fun findDraft(
        id: Long,
        lock: Boolean = false
    ): SpotDraftRow? = jdbc.query(
        """SELECT s.*, a.object_key FROM spot_drafts s
            LEFT JOIN image_assets a ON a.id = s.photo_asset_id
            WHERE s.id = :id""" + if (lock) " FOR UPDATE OF s" else "",
        MapSqlParameterSource("id", id)
    ) { row, _ -> draft(row) }.singleOrNull()

    fun extraPhotos(id: Long): List<SpotPhoto> = jdbc.query(
        """SELECT p.photo_asset_id, p.photo_url, a.object_key FROM spot_extra_photos p
            LEFT JOIN image_assets a ON a.id = p.photo_asset_id
            WHERE p.spot_id = :id ORDER BY p.position""",
        MapSqlParameterSource("id", id)
    ) { row, _ -> photo(row) ?: SpotPhoto(null, null, row.getString("photo_url")) }

    fun replaceExtraPhotos(id: Long, photos: List<SpotPhoto>, draft: Boolean) {
        jdbc.update("DELETE FROM spot_extra_photos WHERE spot_id = :id", MapSqlParameterSource("id", id))
        photos.forEachIndexed { index, photo ->
            jdbc.update(
                """INSERT INTO spot_extra_photos (advertisement_id, draft_id, position, photo_asset_id, photo_url)
                    VALUES (:advertisementId, :draftId, :position, :assetId, :url)""",
                MapSqlParameterSource("advertisementId", id.takeUnless { draft })
                    .addValue("draftId", id.takeIf { draft })
                    .addValue("position", index + 2)
                    .addValue("assetId", photo.assetId)
                    .addValue("url", photo.url)
            )
        }
    }

    fun insertDraft(
        id: Long,
        content: SpotContent,
        photoAssetId: Long?,
        now: Instant
    ) {
        jdbc.update(
            """INSERT INTO spot_drafts (id, name, introduction, description, tags, location_guide, external_link, place_provider,
                    place_external_id, place_name, place_address, starts_on, ends_on, photo_asset_id,
                    created_at, updated_at)
                VALUES (:id, :name, :introduction, :description, :tags::jsonb, :locationGuide, :externalLink, :placeProvider,
                    :placeExternalId, :placeName, :placeAddress, :startsOn, :endsOn, :photoAssetId, :now, :now)""",
            draftParameters(id, content, photoAssetId, now)
        )
    }

    fun updateDraft(
        id: Long,
        content: SpotContent,
        photoAssetId: Long?,
        now: Instant
    ) {
        jdbc.update(
            """UPDATE spot_drafts SET name = :name, introduction = :introduction,
                    description = :description, tags = :tags::jsonb,
                    location_guide = :locationGuide, external_link = :externalLink,
                    place_provider = :placeProvider, place_external_id = :placeExternalId,
                    place_name = :placeName, place_address = :placeAddress, starts_on = :startsOn,
                    ends_on = :endsOn, photo_asset_id = :photoAssetId, updated_at = :now
                WHERE id = :id""",
            draftParameters(id, content, photoAssetId, now)
        )
    }

    fun deleteDraft(id: Long) {
        jdbc.update("DELETE FROM spot_drafts WHERE id = :id", MapSqlParameterSource("id", id))
    }

    /** Registers a spot under [id]. The content holds everything that is required. */
    fun register(
        id: Long,
        content: SpotContent,
        photo: SpotPhoto,
        now: Instant
    ) {
        jdbc.update(
            """INSERT INTO feed_advertisements (id, name, introduction, description, tags, location_guide, external_link,
                    place_provider, place_external_id, place_name, place_address, starts_at, ends_at,
                    photo_asset_id, photo_url, active, created_at, updated_at)
                VALUES (:id, :name, :introduction, :description, :tags::jsonb, :locationGuide, :externalLink, :placeProvider,
                    :placeExternalId, :placeName, :placeAddress, :startsAt, :endsAt, :photoAssetId, :photoUrl,
                    TRUE, :now, :now)""",
            registeredParameters(id, content, photo, now)
        )
    }

    /** Changes what a registered spot shows. Whether it was stopped stays as it is. */
    fun update(
        id: Long,
        content: SpotContent,
        photo: SpotPhoto,
        now: Instant
    ) {
        jdbc.update(
            """UPDATE feed_advertisements SET name = :name, introduction = :introduction,
                    description = :description, tags = :tags::jsonb,
                    location_guide = :locationGuide, external_link = :externalLink,
                    place_provider = :placeProvider, place_external_id = :placeExternalId,
                    place_name = :placeName, place_address = :placeAddress, starts_at = :startsAt,
                    ends_at = :endsAt, photo_asset_id = :photoAssetId, photo_url = :photoUrl, updated_at = :now
                WHERE id = :id""",
            registeredParameters(id, content, photo, now)
        )
    }

    fun recordChange(
        spotId: Long,
        content: String,
        adminId: Long,
        now: Instant
    ) {
        jdbc.update(
            """INSERT INTO spot_changes (spot_id, content, admin_id, changed_at)
                VALUES (:spotId, :content, :adminId, :now)""",
            MapSqlParameterSource("spotId", spotId)
                .addValue("content", content)
                .addValue("adminId", adminId)
                .addValue("now", Timestamp.from(now))
        )
    }

    /** Stops a spot at [now]. It is not shown again. */
    fun stop(
        id: Long,
        now: Instant
    ) {
        jdbc.update(
            """UPDATE feed_advertisements SET active = FALSE, stopped_at = :now, updated_at = :now
                WHERE id = :id""",
            MapSqlParameterSource("id", id).addValue("now", Timestamp.from(now))
        )
    }

    /** What was changed in a spot, the latest first. */
    fun findChanges(spotId: Long): List<SpotChangeRow> = jdbc.query(
        """SELECT content, changed_at FROM spot_changes WHERE spot_id = :spotId
            ORDER BY changed_at DESC, id DESC""",
        MapSqlParameterSource("spotId", spotId)
    ) { row, _ -> SpotChangeRow(row.getTimestamp("changed_at").toInstant(), row.getString("content")) }

    private fun contentParameters(
        id: Long,
        content: SpotContent,
        now: Instant
    ) = MapSqlParameterSource("id", id)
        .addValue("name", content.name)
        .addValue("introduction", content.introduction)
        .addValue("description", content.description)
        .addValue("tags", mapper.writeValueAsString(content.tags))
        .addValue("locationGuide", content.locationGuide)
        .addValue("externalLink", content.externalLink)
        .addValue("placeProvider", content.place?.provider)
        .addValue("placeExternalId", content.place?.externalId)
        .addValue("placeName", content.place?.name)
        .addValue("placeAddress", content.place?.address)
        .addValue("now", Timestamp.from(now))

    private fun draftParameters(
        id: Long,
        content: SpotContent,
        photoAssetId: Long?,
        now: Instant
    ) = contentParameters(id, content, now)
        .addValue("startsOn", content.startDate?.let(Date::valueOf))
        .addValue("endsOn", content.endDate?.let(Date::valueOf))
        .addValue("photoAssetId", photoAssetId)

    private fun registeredParameters(
        id: Long,
        content: SpotContent,
        photo: SpotPhoto,
        now: Instant
    ) = contentParameters(id, content, now)
        .addValue("startsAt", Timestamp.from(SpotPeriod.startsAt(requireNotNull(content.startDate))))
        .addValue("endsAt", Timestamp.from(SpotPeriod.endsAt(requireNotNull(content.endDate))))
        .addValue("photoAssetId", photo.assetId)
        .addValue("photoUrl", photo.url)

    private fun draft(row: ResultSet) = SpotDraftRow(
        id = row.getLong("id"),
        content = content(
            row,
            row.getDate("starts_on")?.toLocalDate(),
            row.getDate("ends_on")?.toLocalDate()
        ),
        photo = photo(row),
        createdAt = row.getTimestamp("created_at").toInstant(),
        updatedAt = row.getTimestamp("updated_at").toInstant()
    )

    private fun registered(row: ResultSet): RegisteredSpotRow {
        val startsAt = row.getTimestamp("starts_at")?.toInstant()
        val endsAt = row.getTimestamp("ends_at")?.toInstant()
        return RegisteredSpotRow(
            id = row.getLong("id"),
            content = content(row, startsAt?.let(SpotPeriod::firstDay), endsAt?.let(SpotPeriod::lastDay)),
            photo = photo(row) ?: SpotPhoto(null, null, row.getString("photo_url")),
            active = row.getBoolean("active"),
            startsAt = startsAt,
            endsAt = endsAt,
            stoppedAt = row.getTimestamp("stopped_at")?.toInstant(),
            createdAt = row.getTimestamp("created_at").toInstant(),
            updatedAt = row.getTimestamp("updated_at").toInstant()
        )
    }

    private fun content(
        row: ResultSet,
        startDate: LocalDate?,
        endDate: LocalDate?
    ): SpotContent {
        val provider = row.getString("place_provider")
        return SpotContent(
            name = row.getString("name"),
            introduction = row.getString("introduction"),
            description = row.getString("description"),
            tags = mapper.readValue(row.getString("tags")),
            locationGuide = row.getString("location_guide"),
            externalLink = row.getString("external_link"),
            place = provider?.let {
                PlaceDetails.of(
                    it,
                    row.getString("place_external_id"),
                    row.getString("place_name"),
                    row.getString("place_address")
                )
            },
            startDate = startDate,
            endDate = endDate
        )
    }

    // The uploaded file of a row, or null when the row has none.
    private fun photo(row: ResultSet): SpotPhoto? {
        val assetId = row.getLong("photo_asset_id").takeUnless { row.wasNull() } ?: return null
        return SpotPhoto(assetId, row.getString("object_key"), null)
    }
}
