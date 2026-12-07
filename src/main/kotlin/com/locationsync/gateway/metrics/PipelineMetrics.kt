package com.locationsync.gateway.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import jakarta.inject.Singleton
import java.time.Duration

/**
 * Business metrics for the sync pipeline, exposed on /prometheus.
 *
 * Prometheus names (Micrometer adds the _total / _seconds suffixes):
 * - location_sync_messages_total{topic, result}     processed | retried | dlq
 * - location_sync_conflicts_detected_total{field, source}
 * - location_sync_decisions_total{outcome, rule}
 * - location_sync_ai_predictions_total{result}      applied | kept | unavailable
 * - location_sync_conflict_resolution_seconds       histogram of ConflictConsumer handling time
 */
@Singleton
class PipelineMetrics(private val registry: MeterRegistry) {

    private val resolutionTimer: Timer = Timer.builder("location_sync.conflict.resolution")
        .description("Time to resolve, persist and execute one conflict")
        .publishPercentileHistogram()
        .register(registry)

    init {
        // Register at 0 so Prometheus sees the first increment: rate()/increase() need an earlier
        // sample, and without one the first DLQ message would never trigger MessagesSentToDlq.
        for (topic in listOf("location.snapshots", "location.conflicts")) {
            for (result in listOf("processed", "retried", "dlq")) {
                Counter.builder("location_sync.messages").tags("topic", topic, "result", result).register(registry)
            }
        }
        AiResult.entries.forEach {
            Counter.builder("location_sync.ai.predictions").tags("result", it.label).register(registry)
        }
    }

    fun messageProcessed(topic: String) = count("location_sync.messages", "topic", topic, "result", "processed")

    fun messageRetried(topic: String) = count("location_sync.messages", "topic", topic, "result", "retried")

    fun messageSentToDlq(topic: String) = count("location_sync.messages", "topic", topic, "result", "dlq")

    fun conflictDetected(field: String, source: String) =
        count("location_sync.conflicts.detected", "field", field, "source", source)

    fun decisionMade(outcome: String, rule: String?) =
        count("location_sync.decisions", "outcome", outcome, "rule", rule ?: "none")

    fun aiPrediction(result: AiResult) = count("location_sync.ai.predictions", "result", result.label)

    fun recordResolution(duration: Duration) = resolutionTimer.record(duration)

    private fun count(name: String, vararg tags: String) =
        Counter.builder(name).tags(*tags).register(registry).increment()

    enum class AiResult(val label: String) {
        /** AI outcome replaced FLAG_FOR_REVIEW */
        APPLIED("applied"),
        /** AI answered but was unsure or also said FLAG_FOR_REVIEW */
        KEPT("kept"),
        /** AI service unreachable or errored */
        UNAVAILABLE("unavailable")
    }
}
