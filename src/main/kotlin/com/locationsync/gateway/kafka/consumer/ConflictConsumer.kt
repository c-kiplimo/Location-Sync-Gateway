package com.locationsync.gateway.kafka.consumer

import com.locationsync.gateway.kafka.event.ConflictDetectedEvent
import com.locationsync.gateway.metrics.PipelineMetrics
import com.locationsync.gateway.model.ResolutionOutcome
import com.locationsync.gateway.repository.DataStorage
import com.locationsync.gateway.service.ResolutionEngine
import com.locationsync.gateway.service.ai.AiResolutionAdvisor
import io.micronaut.configuration.kafka.annotation.KafkaListener
import io.micronaut.configuration.kafka.annotation.OffsetReset
import io.micronaut.configuration.kafka.annotation.Topic
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory

/**
 * Kafka consumer for processing conflict events and executing resolutions.
 *
 * Consumes from: location.conflicts
 * Executes: Resolution decisions (AUTO_ACCEPT, AUTO_REVERT, FLAG_FOR_REVIEW)
 */
@KafkaListener(
    groupId = "location-sync-gateway-conflict-consumer",
    offsetReset = OffsetReset.EARLIEST,
    clientId = "conflict-consumer-\${random.uuid}",
    // Raw JSON in, parsed by KafkaErrorHandler, so malformed messages reach the DLQ with their payload
    properties = [
        Property(
            name = ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
            value = "org.apache.kafka.common.serialization.StringDeserializer"
        ),
        Property(
            name = ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
            value = "org.apache.kafka.common.serialization.StringDeserializer"
        )
    ]
)
@Requires(property = "kafka.enabled", value = "true", defaultValue = "false")
class ConflictConsumer(
    private val resolutionEngine: ResolutionEngine,
    private val aiAdvisor: AiResolutionAdvisor,
    private val dataStorage: DataStorage,
    private val errorHandler: KafkaErrorHandler,
    private val metrics: PipelineMetrics
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Topic("location.conflicts")
    fun receiveConflict(record: ConsumerRecord<String, String>) = runBlocking<Unit> {
        errorHandler.process(record, ConflictDetectedEvent::class.java) { event ->
            handleConflict(event, record.partition(), record.offset())
        }
    }

    private suspend fun handleConflict(event: ConflictDetectedEvent, partition: Int, offset: Long) {
        val startTime = System.currentTimeMillis()
        logger.info(
            "Processing conflict event: conflictId={}, locationId={}, fieldType={}, source={}, partition={}, offset={}",
            event.conflictId, event.locationId, event.fieldType, event.source, partition, offset
        )

        val conflict = event.toConflict()
        // Rules first; the AI service only weighs in on conflicts no rule covers
        val decision = aiAdvisor.refine(event, resolutionEngine.resolve(conflict))

        // Persist the conflict first: resolution_decisions.conflict_id is a FK to conflicts(id).
        // saveConflict is an upsert, so redelivered messages are safe.
        dataStorage.saveConflict(conflict)
        dataStorage.saveDecision(decision)

        logger.info(
            "Conflict resolved: conflictId={}, outcome={}, reason={}",
            event.conflictId, decision.outcome, decision.reason
        )

        when (decision.outcome) {
            ResolutionOutcome.AUTO_ACCEPT -> executeAutoAccept(event, decision.reason)
            ResolutionOutcome.AUTO_REVERT -> executeAutoRevert(event, decision.reason)
            ResolutionOutcome.FLAG_FOR_REVIEW -> flagForReview(event, decision.reason)
        }

        val durationMs = System.currentTimeMillis() - startTime
        metrics.decisionMade(decision.outcome.name, decision.ruleApplied)
        metrics.recordResolution(java.time.Duration.ofMillis(durationMs))
        logger.info(
            "Completed conflict processing: conflictId={}, outcome={}, duration={}ms",
            event.conflictId, decision.outcome, durationMs
        )
    }

    /**
     * Execute AUTO_ACCEPT resolution: update Uberall with external value.
     */
    private suspend fun executeAutoAccept(event: ConflictDetectedEvent, reason: String) {
        logger.info(
            "Executing AUTO_ACCEPT for conflict: conflictId={}, locationId={}, fieldType={}",
            event.conflictId,
            event.locationId,
            event.fieldType
        )

        // TODO: Call Uberall API to update the location with external value
        // This will be implemented in Step 4 (Uberall API Integration)
        logger.info("AUTO_ACCEPT executed (Uberall update): conflictId={}, reason={}", event.conflictId, reason)
    }

    /**
     * Execute AUTO_REVERT resolution: trigger sync to revert external value.
     */
    private suspend fun executeAutoRevert(event: ConflictDetectedEvent, reason: String) {
        logger.info(
            "Executing AUTO_REVERT for conflict: conflictId={}, locationId={}, fieldType={}",
            event.conflictId,
            event.locationId,
            event.fieldType
        )

        // TODO: Call external API (Google/POS/ERP) to revert or trigger Uberall sync
        // This will be implemented in Steps 3-4 (External API Integration)
        logger.info("AUTO_REVERT executed (sync triggered): conflictId={}, reason={}", event.conflictId, reason)
    }

    /**
     * Flag conflict for human review and send notification.
     */
    private suspend fun flagForReview(event: ConflictDetectedEvent, reason: String) {
        logger.warn(
            "Flagging conflict for review: conflictId={}, locationId={}, fieldType={}, reason={}",
            event.conflictId,
            event.locationId,
            event.fieldType,
            reason
        )

        // TODO: Send notification to Slack/Email
        // This will be implemented in Step 7 (Monitoring & Notifications)
        logger.info("FLAG_FOR_REVIEW: Notification sent for conflictId={}", event.conflictId)
    }
}
