package com.bunch.admin.application

import com.bunch.feed.domain.SpotContent
import com.bunch.place.domain.PlaceDetails
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** What the history of a spot says about an edit (admin specification 9.4.13): one line for each value changed. */
object AdminSpotChanges {
    private val day = DateTimeFormatter.ofPattern("yyyy.MM.dd")

    fun describe(
        before: SpotContent,
        after: SpotContent,
        photoChanged: Boolean,
        extraPhotosChanged: Boolean
    ): List<String> = listOfNotNull(
        "대표 사진 변경".takeIf { photoChanged },
        "추가 사진 변경".takeIf { extraPhotosChanged },
        line("상세 소개", before.description, after.description),
        line("장소명", before.name, after.name),
        line("한 줄 소개", before.introduction, after.introduction),
        line("태그", tags(before.tags), tags(after.tags)),
        placeLine(before.place, after.place),
        line("위치 안내", before.locationGuide, after.locationGuide),
        line("연결 링크", before.externalLink, after.externalLink),
        line("노출 기간", period(before.startDate, before.endDate), period(after.startDate, after.endDate))
    )

    private fun line(
        label: String,
        before: String?,
        after: String?
    ): String? = if (before == after) null else "$label ${quoted(before)} → ${quoted(after)}"

    private fun quoted(value: String?): String = value?.let { "‘$it’" } ?: "없음"

    private fun tags(values: List<String>): String? = values.takeIf { it.isNotEmpty() }?.joinToString(", ")

    // Compared as places: another place may read the same.
    private fun placeLine(
        before: PlaceDetails?,
        after: PlaceDetails?
    ): String? =
        if (before == after) null else "장소 ${quoted(before?.let(::place))} → ${quoted(after?.let(::place))}"

    // The provider and its id are shown by no screen; two places of one name differ by their address.
    private fun place(place: PlaceDetails): String =
        listOfNotNull(place.name, place.address).joinToString(", ")

    private fun period(
        start: LocalDate?,
        end: LocalDate?
    ): String? = if (start == null && end == null) null else "${format(start)} - ${format(end)}"

    private fun format(date: LocalDate?): String = date?.format(day) ?: "없음"
}
