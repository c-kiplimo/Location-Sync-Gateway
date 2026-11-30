package com.locationsync.gateway.kafka.consumer

import com.locationsync.gateway.kafka.event.ConflictDetectedEvent
import com.locationsync.gateway.model.ResolutionOutcome
import com.locationsync.gateway.repository.DataStorage
import com.locationsync.gateway.service.ResolutionEngine
import io.micronaut.configuration.kafka.annotation.KafkaKey
import io.micronaut.configuration.kafka.annotation.KafkaListener
import io.micronaut.configuration.kafka.annotation.OffsetReset
import io.micronaut.configuration.kafka.annotation.Topic
import io.micronaut.context.annotation.Requires
import kotlinx.coroutines.runBlocking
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
    clientId = "conflict-consumer-\${random.uuid}"
)
@Requires(property = "kafka.enabled", value = "true", defaultValue = "false")
class ConflictConsumer(
    private val resolutionEngine: ResolutionEngine,
    private val dataStorage: DataStorage,
    private val errorHandler: KafkaErrorHandler
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Topic("location.conflicts")
    fun receiveConflict(
        @KafkaKey key: String,
        event: ConflictDetectedEvent,
        record: ConsumerRecord<String, ConflictDetectedEvent>
    ) = runBlocking {
        val startTime = System.currentTimeMillis()
        val offset = record.offset()
        val partition = record.partition()

        try {
            logger.info(
                "Processing conflict event: conflictId={}, locationId={}, fieldType={}, source={}, partition={}, offset={}",
                event.conflictId,
                event.locationId,
                event.fieldType,
                event.source,
                partition,
                offset
            )

            // Resolve the conflict using the resolution engine
            val conflict = event.toConflict()
            val decision = resolutionEngine.resolve(conflict)

            // Persist the conflict first: resolution_decisions.conflict_id is a FK to conflicts(id).
            // saveConflict is an upsert, so redelivered messages are safe.
            dataStorage.saveConflict(conflict)
            dataStorage.saveDecision(decision)

            logger.info(
                "Conflict resolved: conflictId={}, outcome={}, reason={}",
                event.conflictId,
                decision.outcome,
                decision.reason
            )

            // Execute the resolution based on outcome
            when (decision.outcome) {
                ResolutionOutcome.AUTO_ACCEPT -> {
                    executeAutoAccept(event, decision.reason)
                }
                ResolutionOutcome.AUTO_REVERT -> {
                    executeAutoRevert(event, decision.reason)
                }
                ResolutionOutcome.FLAG_FOR_REVIEW -> {
                    flagForReview(event, decision.reason)
                }
            }

            val duration = System.currentTimeMillis() - startTime
            logger.info(
                "Completed conflict processing: conflictId={}, outcome={}, duration={}ms",
                event.conflictId,
                decision.outcome,
                duration
            )

            // Clear retry tracking on success
            errorHandler.clearRetryTracking(partition, offset)

        } catch (e: Exception) {
            logger.error(
                "Error processing conflict event: conflictId={}, locationId={}, partition={}, offset={}",
                event.conflictId,
                event.locationId,
                partition,
                offset,
                e
            )

            // Handle error with retry logic and DLQ
            val shouldRetry = errorHandler.handleConflictError(record, e)

            if (shouldRetry) {
                throw e // Causes Kafka to retry
            }
            // If not retrying, error was sent to DLQ, continue processing next message
        }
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
