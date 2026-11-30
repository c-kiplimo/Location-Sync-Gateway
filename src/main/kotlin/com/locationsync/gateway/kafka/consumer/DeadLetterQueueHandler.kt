package com.locationsync.gateway.kafka.consumer

import io.micronaut.configuration.kafka.annotation.KafkaClient
import io.micronaut.configuration.kafka.annotation.KafkaKey
import io.micronaut.configuration.kafka.annotation.Topic
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * Dead Letter Queue (DLQ) producer for failed messages.
 *
 * When a message fails processing after max retries, it's sent here
 * for manual inspection and reprocessing.
 */
@KafkaClient(id = "dlq-producer")
@Requires(property = "kafka.enabled", value = "true", defaultValue = "true")
interface DeadLetterQueueProducer {

    @Topic("location.snapshots.dlq")
    fun sendSnapshotToDLQ(
        @KafkaKey key: String,
        envelope: FailedMessageEnvelope
    )

    @Topic("location.conflicts.dlq")
    fun sendConflictToDLQ(
        @KafkaKey key: String,
        envelope: FailedMessageEnvelope
    )
}

/**
 * Wrapper for failed messages with error context.
 */
data class FailedMessageEnvelope(
    val originalMessage: String,  // JSON serialized
    val originalKey: String,
    val originalTopic: String,
    val originalPartition: Int,
    val originalOffset: Long,
    val errorMessage: String,
    val errorStackTrace: String,
    val failedAt: Instant = Instant.now(),
    val attemptCount: Int,
    val lastAttemptAt: Instant = Instant.now()
)

/**
 * Sends failed messages to the DLQ topic matching their source topic.
 */
@Singleton
class DeadLetterQueueHandler(
    private val dlqProducer: DeadLetterQueueProducer
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Send a failed record to its DLQ, keeping the raw payload so it can be inspected and replayed.
     */
    fun send(record: ConsumerRecord<String, *>, error: Throwable, attemptCount: Int) {
        val key = record.key() ?: "null"
        try {
            val envelope = FailedMessageEnvelope(
                originalMessage = record.value()?.toString() ?: "",
                originalKey = key,
                originalTopic = record.topic(),
                originalPartition = record.partition(),
                originalOffset = record.offset(),
                errorMessage = error.message ?: error.javaClass.name,
                errorStackTrace = error.stackTraceToString(),
                attemptCount = attemptCount
            )

            when (record.topic()) {
                CONFLICTS_TOPIC -> dlqProducer.sendConflictToDLQ(key, envelope)
                else -> dlqProducer.sendSnapshotToDLQ(key, envelope)
            }

            logger.warn(
                "Sent message to DLQ: topic={}, partition={}, offset={}, attempts={}, error={}",
                record.topic(), record.partition(), record.offset(), attemptCount, error.message
            )
        } catch (dlqError: Exception) {
            logger.error(
                "CRITICAL: Failed to send message to DLQ! Original error: {}, DLQ error: {}",
                error.message, dlqError.message, dlqError
            )
        }
    }

    private companion object {
        const val CONFLICTS_TOPIC = "location.conflicts"
    }
}
