package com.locationsync.gateway.kafka.consumer

import com.locationsync.gateway.metrics.PipelineMetrics
import io.micronaut.json.JsonMapper
import jakarta.inject.Singleton
import kotlinx.coroutines.delay
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory

/**
 * Centralized error handling for Kafka consumers: parsing, in-process retries and DLQ.
 *
 * Consumers receive the raw JSON string and hand it to [process]. Retries happen here rather
 * than by rethrowing, because a rethrown exception is only logged by Micronaut and the record is
 * skipped, so a "retry by throwing" never re-delivers the message.
 *
 * - Malformed JSON is not retryable and goes straight to the DLQ with the original payload.
 * - Retryable processing errors are retried up to [MAX_ATTEMPTS] times with linear backoff.
 * - Non-retryable errors, or retryable ones that exhaust their attempts, go to the DLQ.
 */
@Singleton
class KafkaErrorHandler(
    private val dlqHandler: DeadLetterQueueHandler,
    private val jsonMapper: JsonMapper,
    private val metrics: PipelineMetrics
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Parse [record] as [type] and run [handler] on it with retries.
     *
     * @return true if the record was processed, false if it was sent to the DLQ.
     */
    suspend fun <T> process(
        record: ConsumerRecord<String, String>,
        type: Class<T>,
        handler: suspend (T) -> Unit
    ): Boolean {
        val event = try {
            jsonMapper.readValue(record.value() ?: "", type)
                ?: throw IllegalArgumentException("Record value is empty")
        } catch (e: Exception) {
            logger.warn(
                "Malformed message, sending to DLQ: topic={}, partition={}, offset={}, error={}",
                record.topic(), record.partition(), record.offset(), e.message
            )
            dlqHandler.send(record, e, attemptCount = 1)
            metrics.messageSentToDlq(record.topic())
            return false
        }

        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                handler(event)
                metrics.messageProcessed(record.topic())
                return true
            } catch (e: Exception) {
                val retryable = isRetryableError(e)
                if (!retryable || attempt == MAX_ATTEMPTS) {
                    logger.error(
                        "Giving up on message after {} attempt(s) (retryable={}), sending to DLQ: " +
                            "topic={}, partition={}, offset={}",
                        attempt, retryable, record.topic(), record.partition(), record.offset(), e
                    )
                    dlqHandler.send(record, e, attempt)
                    metrics.messageSentToDlq(record.topic())
                    return false
                }
                logger.warn(
                    "Processing failed (attempt {}/{}), retrying: topic={}, partition={}, offset={}, error={}",
                    attempt, MAX_ATTEMPTS, record.topic(), record.partition(), record.offset(), e.message
                )
                metrics.messageRetried(record.topic())
                delay(BACKOFF_MS * attempt)
            }
        }
        return false
    }

    /**
     * Retryable: network issues, temporary unavailability, timeouts, unknown failures.
     * Non-retryable: bad data that will fail the same way every time.
     */
    internal fun isRetryableError(error: Throwable): Boolean = when (error) {
        is com.fasterxml.jackson.core.JsonProcessingException -> false
        is io.micronaut.core.serialize.exceptions.SerializationException -> false
        is IllegalArgumentException -> false
        is NullPointerException -> false
        else -> true
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        const val BACKOFF_MS = 200L
    }
}
