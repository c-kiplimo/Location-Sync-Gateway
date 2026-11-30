package com.locationsync.gateway.client.ai

import com.locationsync.gateway.model.ResolutionOutcome
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Post
import io.micronaut.http.client.annotation.Client
import io.micronaut.serde.annotation.Serdeable

/**
 * HTTP client for the Python location-sync-ai-service.
 * Base URL and timeouts come from micronaut.http.services.ai-service in application.yml.
 */
@Client(id = "ai-service")
interface AiServiceClient {

    @Post("/api/v1/resolution/predict")
    suspend fun predictResolution(@Body request: AiResolutionRequest): AiResolutionPrediction
}

/** Mirrors ResolutionPredictionRequest in the AI service. */
@Serdeable
data class AiResolutionRequest(
    val conflict: AiConflictData
)

/** Mirrors ConflictData in the AI service. Enum values are sent by name. */
@Serdeable
data class AiConflictData(
    val locationId: Long,
    val fieldType: String,
    val source: String,
    val externalValue: Any?,
    val uberallValue: Any?,
    val qualityScore: Int?,
    val anomalyScore: Double?,
    val confidence: Double
)

/** Mirrors ResolutionPredictionResponse in the AI service. */
@Serdeable
data class AiResolutionPrediction(
    val predictedOutcome: ResolutionOutcome,
    val confidence: Double,
    val reasoning: List<String> = emptyList(),
    val mlScore: Double? = null
)
