package com.locationsync.gateway.kafka.consumer

import jakarta.inject.Singleton
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory

/**
 * Centralized error handling for Kafka consumers.
 *
 * Provides retry logic and dead-letter queue integration.
 */
@Singleton
class KafkaErrorHandler(
    private val dlqHandler: DeadLetterQueueHandler
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // Track retry attempts per message (partition:offset -> attempt count)
    private val retryAttempts = mutableMapOf<String, Int>()
    private val maxRetries = 3

    /**
     * Handle error for snapshot consumer.
     *
     * @return true if should retry, false if should send to DLQ
     */
    fun handleSnapshotError(
        record: ConsumerRecord<String, *>,
        error: Exception
    ): Boolean {
        val messageKey = "${record.partition()}:${record.offset()}"
        val attempts = retryAttempts.getOrDefault(messageKey, 0) + 1
        retryAttempts[messageKey] = attempts

        logger.error(
            "Error processing snapshot (attempt $attempts/$maxRetries): topic={}, partition={}, offset={}, error={}",
            record.topic(),
            record.partition(),
            record.offset(),
            error.message,
            error
        )

        return if (attempts < maxRetries) {
            if (isRetryableError(error)) {
                logger.info("Will retry snapshot processing: attempt $attempts/$maxRetries")
                true // Retry
            } else {
                logger.warn("Non-retryable error detected, sending to DLQ immediately")
                dlqHandler.sendSnapshotToDLQ(record, error, attempts)
                retryAttempts.remove(messageKey)
                false // Don't retry
            }
        } else {
            logger.warn("Max retries ($maxRetries) exceeded, sending to DLQ")
            dlqHandler.sendSnapshotToDLQ(record, error, attempts)
            retryAttempts.remove(messageKey)
            false // Don't retry
        }
    }

    /**
     * Handle error for conflict consumer.
     */
    fun handleConflictError(
        record: ConsumerRecord<String, *>,
        error: Exception
    ): Boolean {
        val messageKey = "${record.partition()}:${record.offset()}"
        val attempts = retryAttempts.getOrDefault(messageKey, 0) + 1
        retryAttempts[messageKey] = attempts

        logger.error(
            "Error processing conflict (attempt $attempts/$maxRetries): topic={}, partition={}, offset={}, error={}",
            record.topic(),
            record.partition(),
            record.offset(),
            error.message,
            error
        )

        return if (attempts < maxRetries) {
            if (isRetryableError(error)) {
                logger.info("Will retry conflict processing: attempt $attempts/$maxRetries")
                true // Retry
            } else {
                logger.warn("Non-retryable error detected, sending to DLQ immediately")
                dlqHandler.sendConflictToDLQ(record, error, attempts)
                retryAttempts.remove(messageKey)
                false // Don't retry
            }
        } else {
            logger.warn("Max retries ($maxRetries) exceeded, sending to DLQ")
            dlqHandler.sendConflictToDLQ(record, error, attempts)
            retryAttempts.remove(messageKey)
            false // Don't retry
        }
    }

    /**
     * Clear retry tracking for successfully processed message.
     */
    fun clearRetryTracking(partition: Int, offset: Long) {
        val messageKey = "$partition:$offset"
        retryAttempts.remove(messageKey)
    }

    /**
     * Determine if error is retryable.
     *
     * Retryable: network issues, temporary unavailability, timeouts
     * Non-retryable: parsing errors, validation errors, bad data
     */
    private fun isRetryableError(error: Exception): Boolean {
        return when (error) {
            is java.net.SocketException -> true
            is java.net.SocketTimeoutException -> true
            is java.io.IOException -> true
            is org.apache.kafka.common.errors.TimeoutException -> true
            is com.fasterxml.jackson.core.JsonParseException -> false
            is IllegalArgumentException -> false
            is NullPointerException -> false
            else -> true // Default to retryable for unknown errors
        }
    }

    /**
     * Get current retry statistics for monitoring.
     */
    fun getRetryStatistics(): Map<String, Int> {
        return retryAttempts.toMap()
    }
}
