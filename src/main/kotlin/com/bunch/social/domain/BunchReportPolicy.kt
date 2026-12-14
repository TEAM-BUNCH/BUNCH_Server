package com.bunch.social.domain

import com.bunch.bunch.domain.Bunch
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.regex.Pattern

object BunchReportPolicy {
    private val grapheme = Pattern.compile("\\X")
    private const val MAX_NOTE_LENGTH = 200

    fun detail(reason: BunchReportReason, value: String?): String? {
        val detail = note(value)
        if (reason == BunchReportReason.OTHER && detail == null) throw BusinessException(ErrorCode.INVALID_INPUT)
        return detail
    }

    /** A free text of at most 200 characters, as a person counts them; null when it is blank. */
    fun note(value: String?): String? {
        val note = value?.trim()?.takeIf { it.isNotEmpty() }
        if (note != null && grapheme.matcher(note).results().count() > MAX_NOTE_LENGTH) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        return note
    }

    fun windowStartedAt(now: Instant, latest: Instant?): Instant =
        latest?.takeIf { now.isBefore(it.plus(24, ChronoUnit.HOURS)) } ?: now

    // Call under the reporter Bunch write lock, keeping the check and insert in the same transaction.
    fun requireAvailable(acceptedCount: Long) {
        if (acceptedCount >= 2) throw BusinessException(ErrorCode.BUNCH_REPORT_LIMIT_EXCEEDED)
    }
}
