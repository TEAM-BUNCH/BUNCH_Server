package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminSpotPlaceRequest
import com.bunch.admin.api.dto.AdminSpotRequest
import com.bunch.feed.domain.SpotSaveMode
import com.bunch.feed.domain.SpotContent
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.place.domain.PlaceDetails

/**
 * Reads the form of a spot (admin specification 9.4.7~9.4.9, 9.4.11). The lengths hold for a saved spot too; what is
 * required, and the form of the link, hold for registering. The photo and the days against today are checked where
 * the spot that is already there is known.
 */
object AdminSpotInput {
    private const val MAX_NAME = 15
    private const val MAX_INTRODUCTION = 20
    private const val MAX_DESCRIPTION = 100
    private const val MAX_TAGS = 4
    private const val MAX_TAG = 10
    private const val MAX_LOCATION_GUIDE = 25
    private const val MAX_LINK = 2048
    private val years = 2000..9999
    private val link = Regex("https://[^\\s]+")
    private val grapheme = Regex("\\X")

    fun read(request: AdminSpotRequest): SpotContent {
        val content = SpotContent(
            name = text(request.name, MAX_NAME, "name"),
            introduction = text(request.introduction, MAX_INTRODUCTION, "introduction"),
            description = text(request.description, MAX_DESCRIPTION, "description", trim = false),
            tags = tags(request.tags),
            locationGuide = text(request.locationGuide, MAX_LOCATION_GUIDE, "locationGuide"),
            externalLink = externalLink(request.externalLink),
            place = request.place?.let(::place),
            startDate = request.startDate,
            endDate = request.endDate
        )
        content.startDate?.let { if (it.year !in years) reject("startDate") }
        content.endDate?.let { if (it.year !in years) reject("endDate") }
        if (content.startDate != null && content.endDate != null && content.endDate.isBefore(content.startDate)) {
            reject("endDate")
        }
        if (request.mode == SpotSaveMode.REGISTER) requireComplete(content)
        return content
    }

    /** Whether nothing at all is written, the photo aside. */
    fun isBlank(content: SpotContent): Boolean = content.tags.isEmpty() && listOf(
        content.name,
        content.introduction,
        content.description,
        content.locationGuide,
        content.externalLink,
        content.place,
        content.startDate,
        content.endDate
    ).all { it == null }

    fun reject(field: String): Nothing =
        throw BusinessException(ErrorCode.INVALID_INPUT, mapOf("field" to field))

    private fun requireComplete(content: SpotContent) {
        if (content.name == null) reject("name")
        if (content.introduction == null) reject("introduction")
        if (content.place == null) reject("place")
        if (content.locationGuide == null) reject("locationGuide")
        if (content.startDate == null) reject("startDate")
        if (content.endDate == null) reject("endDate")
        if (content.externalLink != null && !link.matches(content.externalLink)) reject("externalLink")
    }

    private fun text(
        value: String?,
        maximum: Int,
        field: String,
        trim: Boolean = true
    ): String? {
        val text = (if (trim) value?.trim() else value) ?: return null
        if ('\u0000' in text || grapheme.findAll(text).take(maximum + 1).count() > maximum) reject(field)
        return text.takeIf { it.isNotBlank() }
    }

    private fun tags(values: List<String>): List<String> {
        val tags = values.map { text(it, MAX_TAG, "tags") ?: reject("tags") }
        if (tags.size > MAX_TAGS || tags.distinct().size != tags.size) reject("tags")
        return tags
    }

    private fun externalLink(value: String?): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if ('\u0000' in trimmed || trimmed.length > MAX_LINK) reject("externalLink")
        return trimmed
    }

    private fun place(request: AdminSpotPlaceRequest): PlaceDetails = try {
        PlaceDetails.of(request.provider, request.externalId, request.name, request.address?.takeIf { it.isNotBlank() })
    } catch (_: IllegalArgumentException) {
        reject("place")
    }
}
