package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminSpotPerformance
import com.bunch.feed.domain.SpotPeriod
import com.bunch.feed.domain.SpotStatus
import com.bunch.feed.domain.RegisteredSpotRow
import com.bunch.feed.domain.SpotMetricsRow
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** The performance of a spot in its detail (admin specification 9.4.13). */
object AdminSpotPerformances {
    private val HUNDRED = BigDecimal(100)
    private val SMALL = BigDecimal("0.1")
    private const val DIVISION_SCALE = 10

    /** Null for a spot that is still to come: there is nothing to show yet. */
    fun of(
        spot: RegisteredSpotRow,
        status: SpotStatus,
        metrics: SpotMetricsRow?,
        now: Instant
    ): AdminSpotPerformance? {
        if (status == SpotStatus.SCHEDULED) return null
        val firstDay = spot.content.startDate
        val lastDay = firstDay?.let { lastShownDay(spot, now) }
        // A spot that was stopped before it began was never shown.
        val elapsed = firstDay?.let { maxOf(ChronoUnit.DAYS.between(it, requireNotNull(lastDay)) + 1, 0) }
        val impressions = metrics?.impressions ?: 0
        val kokBunches = metrics?.kokBunches ?: 0
        val clicks = metrics?.clicks ?: 0
        val hiddenBunches = metrics?.hiddenBunches ?: 0
        return AdminSpotPerformance(
            startDate = firstDay,
            lastDate = lastDay?.takeIf { elapsed != 0L },
            elapsedDays = elapsed,
            impressions = impressions,
            dailyAverageImpressions = elapsed?.takeIf { it > 0 }?.let { average(impressions, it) },
            kokBunches = kokBunches,
            kokRate = rate(kokBunches, impressions),
            clicks = clicks,
            clickRate = rate(clicks, impressions),
            hiddenBunches = hiddenBunches,
            hiddenRate = rate(hiddenBunches, impressions),
            aggregatedAt = metrics?.aggregatedAt
        )
    }

    // Today, or the day it ended or was stopped when that came first.
    private fun lastShownDay(
        spot: RegisteredSpotRow,
        now: Instant
    ): LocalDate = listOfNotNull(
        SpotPeriod.today(now),
        spot.endsAt?.let(SpotPeriod::lastDay),
        spot.stoppedAt?.let(SpotPeriod::today)
    ).min()

    private fun average(
        total: Long,
        days: Long
    ): Long = BigDecimal(total).divide(BigDecimal(days), 0, RoundingMode.HALF_UP).toLong()

    /** A percentage of the impressions: one decimal place, two when it is under 0.1. Null without an impression. */
    private fun rate(
        count: Long,
        impressions: Long
    ): BigDecimal? {
        if (impressions == 0L) return null
        val exact = BigDecimal(count).multiply(HUNDRED)
            .divide(BigDecimal(impressions), DIVISION_SCALE, RoundingMode.HALF_UP)
        val places = if (exact.signum() > 0 && exact < SMALL) 2 else 1
        return exact.setScale(places, RoundingMode.HALF_UP)
    }
}
