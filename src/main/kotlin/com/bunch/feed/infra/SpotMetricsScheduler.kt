package com.bunch.feed.infra

import com.bunch.feed.domain.SpotMetricsRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock

/** Works out the performance of BUNCH SPOT every hour (admin specification 9.4.13). */
@Component
class SpotMetricsScheduler(
    private val metrics: SpotMetricsRepository,
    private val clock: Clock
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // Scheduling is switched on by SchedulingConfig; without it this method is never called.
    @Scheduled(fixedDelayString = "\${admin.spot-metrics.interval-ms:3600000}")
    fun poll() {
        try {
            aggregate()
        } catch (ex: Exception) {
            // Never include the exception message: it may carry URLs or credentials.
            logger.warn("Working out the performance of spots failed: {}", ex.javaClass.simpleName)
        }
    }

    /** Works them out now. */
    fun aggregate() {
        metrics.aggregate(clock.instant())
    }
}
