package com.locationsync.gateway.service

import com.locationsync.gateway.connector.UberallApiClient
import com.locationsync.gateway.connector.UberallApiException
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import io.micronaut.context.annotation.Property
import jakarta.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.*

/**
 * Executes resolution decisions by applying changes to Uberall and external platforms.
 *
 * Responsibilities:
 * - AUTO_ACCEPT: Update Uberall with external value
 * - AUTO_REVERT: Trigger sync to push Uberall value to external platforms
 * - Track execution results and errors
 *
 * Features:
 * - Batch processing for efficiency
 * - Parallel execution where safe
 * - Comprehensive error handling
 * - Execution tracking and metrics
 * - Idempotent operations
 */
@Singleton
class UpdateExecutor(
    private val uberallApiClient: UberallApiClient,

    @Property(name = "location-sync-gateway.executor.parallel-updates")
    private val enableParallelUpdates: Boolean = true,

    @Property(name = "location-sync-gateway.executor.batch-size")
    private val batchSize: Int = 50
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Execute a single resolution decision.
     *
     * @param decision The resolution decision to execute
     * @return Execution result with success/failure details
     */
    suspend fun execute(decision: ResolutionDecision): ExecutionResult {
        logger.info(
            "Executing resolution decision: id={}, locationId={}, outcome={}, field={}",
            decision.id, decision.locationId, decision.outcome, decision.fieldType
        )

        val startTime = Instant.now()

        return try {
            val result = when (decision.outcome) {
                ResolutionOutcome.AUTO_ACCEPT -> executeAutoAccept(decision)
                ResolutionOutcome.AUTO_REVERT -> executeAutoRevert(decision)
                ResolutionOutcome.FLAG_FOR_REVIEW -> {
                    // No execution needed, just log
                    logger.info("Decision {} flagged for review, skipping execution", decision.id)
                    ExecutionResult.skipped(decision.id, "Flagged for manual review")
                }
            }

            val duration = Duration.between(startTime, Instant.now())
            logger.info(
                "Successfully executed decision {} in {}ms",
                decision.id, duration.toMillis()
            )

            result

        } catch (e: UberallApiException) {
            val duration = Duration.between(startTime, Instant.now())
            logger.error(
                "Failed to execute decision {} after {}ms: {}",
                decision.id, duration.toMillis(), e.message, e
            )

            ExecutionResult.failed(
                decisionId = decision.id,
                errorMessage = e.message ?: "Unknown error",
                errorType = "UberallApiException",
                statusCode = e.statusCode
            )

        } catch (e: Exception) {
            val duration = Duration.between(startTime, Instant.now())
            logger.error(
                "Unexpected error executing decision {} after {}ms: {}",
                decision.id, duration.toMillis(), e.message, e
            )

            ExecutionResult.failed(
                decisionId = decision.id,
                errorMessage = e.message ?: "Unknown error",
                errorType = e.javaClass.simpleName
            )
        }
    }

    /**
     * Execute multiple resolution decisions in batch.
     *
     * Processes decisions in batches to avoid overwhelming the API.
     * Can execute in parallel within each batch for better performance.
     *
     * @param decisions List of resolution decisions to execute
     * @return List of execution results
     */
    suspend fun executeBatch(decisions: List<ResolutionDecision>): List<ExecutionResult> {
        logger.info("Executing batch of {} decisions", decisions.size)

        if (decisions.isEmpty()) {
            return emptyList()
        }

        val results = mutableListOf<ExecutionResult>()

        // Process in batches to avoid overwhelming the API
        decisions.chunked(batchSize).forEach { batch ->
            logger.info("Processing batch of {} decisions", batch.size)

            val batchResults = if (enableParallelUpdates) {
                executeParallel(batch)
            } else {
                executeSequential(batch)
            }

            results.addAll(batchResults)
        }

        // Log summary
        val successful = results.count { it.success }
        val failed = results.count { !it.success && it.errorMessage != null }
        val skipped = results.count { it.skipped }

        logger.info(
            "Batch execution complete: total={}, successful={}, failed={}, skipped={}",
            decisions.size, successful, failed, skipped
        )

        return results
    }

    /**
     * Execute AUTO_ACCEPT decision: Update Uberall with external value.
     */
    private suspend fun executeAutoAccept(decision: ResolutionDecision): ExecutionResult {
        logger.info(
            "AUTO_ACCEPT: Updating Uberall field {} with value from {} for location {}",
            decision.fieldType, decision.source, decision.locationId
        )

        try {
            // Build update fields map
            val updateFields = buildUpdateFields(decision.fieldType, decision.externalValue)

            // Update location in Uberall
            val updatedLocation = uberallApiClient.updateLocation(
                locationId = decision.locationId,
                fields = updateFields,
                idempotencyKey = decision.id.toString()
            )

            logger.info(
                "Successfully updated Uberall location {}: field={}, value={}",
                decision.locationId, decision.fieldType, decision.externalValue
            )

            return ExecutionResult.success(
                decisionId = decision.id,
                action = "AUTO_ACCEPT",
                details = "Updated ${decision.fieldType} to '${decision.externalValue}'"
            )

        } catch (e: Exception) {
            logger.error(
                "Failed to execute AUTO_ACCEPT for decision {}: {}",
                decision.id, e.message, e
            )
            throw e
        }
    }

    /**
     * Execute AUTO_REVERT decision: Trigger sync to push Uberall value to external platforms.
     */
    private suspend fun executeAutoRevert(decision: ResolutionDecision): ExecutionResult {
        logger.info(
            "AUTO_REVERT: Triggering sync to revert {} change from {} for location {}",
            decision.fieldType, decision.source, decision.locationId
        )

        try {
            // Trigger sync to push Uberall data to external platforms
            val syncResponse = uberallApiClient.triggerSync(
                locationId = decision.locationId,
                idempotencyKey = decision.id.toString()
            )

            logger.info(
                "Successfully triggered sync for location {}: status={}, syncId={}",
                decision.locationId, syncResponse.status, syncResponse.syncId
            )

            return ExecutionResult.success(
                decisionId = decision.id,
                action = "AUTO_REVERT",
                details = "Triggered sync to revert ${decision.fieldType} (syncId: ${syncResponse.syncId})"
            )

        } catch (e: Exception) {
            logger.error(
                "Failed to execute AUTO_REVERT for decision {}: {}",
                decision.id, e.message, e
            )
            throw e
        }
    }

    /**
     * Build update fields map from field type and value.
     *
     * Maps generic field types to Uberall API field names.
     */
    private fun buildUpdateFields(fieldType: String, value: String): Map<String, Any> {
        return when (fieldType) {
            "PHONE" -> mapOf("phone" to value)
            "WEBSITE" -> mapOf("website" to value)
            "EMAIL" -> mapOf("email" to value)
            "ADDRESS" -> parseAndBuildAddress(value)
            "OPENING_HOURS" -> mapOf("openingHours" to parseOpeningHours(value))
            "COORDINATES" -> parseAndBuildCoordinates(value)
            "CATEGORIES" -> mapOf("categories" to value.split(",").map { it.trim() })
            else -> {
                // Generic field update
                logger.warn("Unknown field type {}, using as-is", fieldType)
                mapOf(fieldType.lowercase() to value)
            }
        }
    }

    /**
     * Parse address string into Uberall address fields.
     */
    private fun parseAndBuildAddress(address: String): Map<String, Any> {
        // Simple parsing - in production you'd use a proper address parser
        val parts = address.split(",").map { it.trim() }

        return when {
            parts.size >= 4 -> mapOf(
                "streetAndNumber" to parts[0],
                "city" to parts[1],
                "province" to parts[2],
                "zip" to parts[3]
            )
            parts.size >= 2 -> mapOf(
                "streetAndNumber" to parts[0],
                "city" to parts[1]
            )
            else -> mapOf("streetAndNumber" to address)
        }
    }

    /**
     * Parse coordinates string into lat/lng fields.
     */
    private fun parseAndBuildCoordinates(coordinates: String): Map<String, Any> {
        val parts = coordinates.split(",").map { it.trim() }

        return if (parts.size == 2) {
            mapOf(
                "lat" to parts[0].toDouble(),
                "lng" to parts[1].toDouble()
            )
        } else {
            logger.warn("Invalid coordinates format: {}", coordinates)
            emptyMap()
        }
    }

    /**
     * Parse opening hours string into Uberall opening hours format.
     */
    private fun parseOpeningHours(hours: String): List<Map<String, Any>> {
        // Simple parsing - in production you'd use a proper hours parser
        // Format: "Monday: 09:00-17:00; Tuesday: 09:00-17:00"
        return hours.split(";").mapNotNull { dayHours ->
            val parts = dayHours.trim().split(":")
            if (parts.size == 2) {
                val day = parts[0].trim()
                val times = parts[1].trim().split("-")
                if (times.size == 2) {
                    mapOf(
                        "dayOfWeek" to mapDayToNumber(day),
                        "from1" to times[0].trim(),
                        "to1" to times[1].trim()
                    )
                } else null
            } else null
        }
    }

    /**
     * Map day name to number (1-7, Monday-Sunday).
     */
    private fun mapDayToNumber(day: String): Int {
        return when (day.uppercase()) {
            "MONDAY", "MON" -> 1
            "TUESDAY", "TUE" -> 2
            "WEDNESDAY", "WED" -> 3
            "THURSDAY", "THU" -> 4
            "FRIDAY", "FRI" -> 5
            "SATURDAY", "SAT" -> 6
            "SUNDAY", "SUN" -> 7
            else -> 1
        }
    }

    /**
     * Execute decisions sequentially.
     */
    private suspend fun executeSequential(decisions: List<ResolutionDecision>): List<ExecutionResult> {
        return decisions.map { decision ->
            execute(decision)
        }
    }

    /**
     * Execute decisions in parallel for better performance.
     *
     * Note: Only safe because each decision updates a different field or location.
     */
    private suspend fun executeParallel(decisions: List<ResolutionDecision>): List<ExecutionResult> {
        return coroutineScope {
            decisions.map { decision ->
                async { execute(decision) }
            }.awaitAll()
        }
    }

    /**
     * Health check for the executor.
     */
    suspend fun healthCheck(): Boolean {
        return try {
            uberallApiClient.healthCheck()
        } catch (e: Exception) {
            logger.error("UpdateExecutor health check failed: {}", e.message)
            false
        }
    }
}

/**
 * Result of executing a resolution decision.
 */
data class ExecutionResult(
    val decisionId: UUID,
    val success: Boolean,
    val action: String?,
    val details: String?,
    val errorMessage: String?,
    val errorType: String?,
    val statusCode: Int?,
    val skipped: Boolean,
    val executedAt: Instant = Instant.now()
) {
    companion object {
        fun success(decisionId: UUID, action: String, details: String): ExecutionResult {
            return ExecutionResult(
                decisionId = decisionId,
                success = true,
                action = action,
                details = details,
                errorMessage = null,
                errorType = null,
                statusCode = null,
                skipped = false
            )
        }

        fun failed(
            decisionId: UUID,
            errorMessage: String,
            errorType: String,
            statusCode: Int? = null
        ): ExecutionResult {
            return ExecutionResult(
                decisionId = decisionId,
                success = false,
                action = null,
                details = null,
                errorMessage = errorMessage,
                errorType = errorType,
                statusCode = statusCode,
                skipped = false
            )
        }

        fun skipped(decisionId: UUID, reason: String): ExecutionResult {
            return ExecutionResult(
                decisionId = decisionId,
                success = true,
                action = null,
                details = reason,
                errorMessage = null,
                errorType = null,
                statusCode = null,
                skipped = true
            )
        }
    }
}
