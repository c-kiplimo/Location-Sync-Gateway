package com.locationsync.gateway.scheduler

import com.locationsync.gateway.connector.LocationConnector
import com.locationsync.gateway.kafka.event.LocationSnapshotEvent
import com.locationsync.gateway.kafka.event.SnapshotPayload
import com.locationsync.gateway.kafka.producer.LocationEventProducerService
import com.locationsync.gateway.model.enums.DataSource
import io.micronaut.context.annotation.Requires
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Scheduled job for ingesting location data from external sources.
 *
 * Runs periodically to pull data from Google My Business, POS systems,
 * and ERP systems, then publishes snapshots to Kafka.
 *
 * Schedule: Every 5 minutes (configurable via application.yml)
 */
@Singleton
@Requires(property = "scheduler.ingestion.enabled", value = "true", defaultValue = "true")
class IngestionScheduler(
    private val connectors: List<LocationConnector>,
    private val eventProducer: LocationEventProducerService
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    // TODO: In production, fetch from database or configuration service
    private val activeLocationIds = listOf(1001L, 1002L, 1003L, 1004L, 1005L)

    /**
     * Scheduled ingestion job.
     *
     * Runs every 5 minutes with 30 second initial delay.
     * Configurable via: scheduler.ingestion.fixed-delay
     */
    @Scheduled(
        fixedDelay = "\${scheduler.ingestion.fixed-delay:5m}",
        initialDelay = "\${scheduler.ingestion.initial-delay:30s}"
    )
    fun ingestLocationData() = runBlocking {
        val startTime = System.currentTimeMillis()
        logger.info("Starting scheduled location data ingestion for {} locations using {} connectors",
            activeLocationIds.size, connectors.size)

        var totalSnapshots = 0
        var totalErrors = 0

        for (connector in connectors) {
            try {
                logger.info("Pulling snapshots from connector: {}", connector.connectorType())

                val snapshots = connector.pullSnapshots(activeLocationIds)

                logger.info("Pulled {} snapshots from {}", snapshots.size, connector.connectorType())

                // Publish each snapshot to Kafka
                snapshots.forEach { snapshot ->
                    try {
                        val event = LocationSnapshotEvent(
                            messageId = UUID.randomUUID().toString(),
                            source = DataSource.valueOf(snapshot.source),
                            payload = SnapshotPayload(
                                locationId = snapshot.locationId,
                                name = snapshot.fields["NAME"],
                                coordinates = snapshot.fields["COORDINATES"]?.let { coords ->
                                    val parts = coords.split(",")
                                    if (parts.size == 2) {
                                        com.locationsync.gateway.kafka.event.Coordinates(
                                            latitude = parts[0].toDoubleOrNull() ?: 0.0,
                                            longitude = parts[1].toDoubleOrNull() ?: 0.0
                                        )
                                    } else null
                                },
                                address = null, // TODO: Parse address from snapshot
                                phone = snapshot.fields["PHONE"],
                                openingHours = emptyList(), // TODO: Parse hours from snapshot
                                categories = snapshot.fields["CATEGORIES"]?.split(",")?.map { it.trim() },
                                website = snapshot.fields["WEBSITE"],
                                email = snapshot.fields["EMAIL"]
                            )
                        )

                        eventProducer.sendSnapshot(event)
                        totalSnapshots++

                    } catch (e: Exception) {
                        logger.error("Failed to publish snapshot for locationId {}: {}",
                            snapshot.locationId, e.message, e)
                        totalErrors++
                    }
                }

            } catch (e: Exception) {
                logger.error("Error pulling snapshots from connector {}: {}",
                    connector.connectorType(), e.message, e)
                totalErrors++
            }
        }

        val duration = System.currentTimeMillis() - startTime
        logger.info("Completed scheduled ingestion: {} snapshots published, {} errors, duration={}ms",
            totalSnapshots, totalErrors, duration)
    }

    /**
     * Health check for scheduler.
     */
    fun isHealthy(): Boolean {
        return connectors.isNotEmpty()
    }
}