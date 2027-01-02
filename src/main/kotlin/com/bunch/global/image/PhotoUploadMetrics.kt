package com.bunch.global.image

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

@Component
class PhotoUploadMetrics(private val registry: MeterRegistry) {
    val r2Head = Stage("r2_head")
    val r2Read = Stage("r2_read")
    val decode = Stage("jpeg_decode")
    val fingerprint = Stage("fingerprint")
    val quality = Stage("quality")
    val webp = Stage("webp")
    val writeOriginal = Stage("r2_write_original")
    val writeThumbnail = Stage("r2_write_thumbnail")
    val cleanup = Stage("cleanup")
    val processing = Stage("processing")
    private val processingToReady = timer("processing_to_ready", Duration.ofHours(6))
    private val sessionToReady = timer("session_to_ready", Duration.ofHours(6))

    private fun timer(name: String, maximum: Duration = Duration.ofMinutes(1)): Timer =
        Timer.builder("photo.upload.stage")
            .tag("stage", name)
            .publishPercentileHistogram()
            .maximumExpectedValue(maximum)
            .register(registry)

    inner class Stage internal constructor(name: String) {
        private val timer = timer(name)

        operator fun <T> invoke(action: () -> T): T {
            val sample = Timer.start(registry)
            return try {
                action()
            } finally {
                sample.stop(timer)
            }
        }
    }

    fun recordReady(createdAt: Instant, processingAt: Instant, readyAt: Instant) {
        processingToReady.record(Duration.between(processingAt, readyAt))
        sessionToReady.record(Duration.between(createdAt, readyAt))
    }
}
