package com.locationsync.gateway.kafka.consumer

import com.locationsync.gateway.kafka.event.LocationSnapshotEvent
import com.locationsync.gateway.kafka.producer.LocationEventProducerService
import com.locationsync.gateway.metrics.PipelineMetrics
import com.locationsync.gateway.service.ConflictDetectionService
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
 * Kafka consumer for processing location snapshot events.
 * Consumes from: location.snapshots
 * Produces to: location.conflicts
 */
@KafkaListener(
    groupId = "location-sync-gateway-snapshot-consumer",
    offsetReset = OffsetReset.EARLIEST,
    clientId = "snapshot-consumer-\${random.uuid}",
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
class SnapshotConsumer(
    private val conflictDetectionService: ConflictDetectionService,
    private val eventProducer: LocationEventProducerService,
    private val errorHandler: KafkaErrorHandler,
    private val metrics: PipelineMetrics
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Topic("location.snapshots")
    fun receiveSnapshot(record: ConsumerRecord<String, String>) = runBlocking<Unit> {
        errorHandler.process(record, LocationSnapshotEvent::class.java) { event ->
            handleSnapshot(event, record.partition(), record.offset())
        }
    }

    private suspend fun handleSnapshot(event: LocationSnapshotEvent, partition: Int, offset: Long) {
        val startTime = System.currentTimeMillis()
        logger.info(
            "Processing snapshot event: locationId={}, source={}, messageId={}, partition={}, offset={}",
            event.payload.locationId, event.source, event.messageId, partition, offset
        )

        val conflicts = conflictDetectionService.detectConflicts(event)

        if (conflicts.isNotEmpty()) {
            logger.info(
                "Detected {} conflicts for locationId={}, source={}",
                conflicts.size, event.payload.locationId, event.source
            )
            eventProducer.sendBatchConflicts(conflicts)
            conflicts.forEach { metrics.conflictDetected(it.fieldType.name, it.source.name) }
        } else {
            logger.debug("No conflicts detected for locationId={}, source={}", event.payload.locationId, event.source)
        }

        logger.info(
            "Completed processing snapshot: locationId={}, conflicts={}, duration={}ms",
            event.payload.locationId, conflicts.size, System.currentTimeMillis() - startTime
        )
    }
}
