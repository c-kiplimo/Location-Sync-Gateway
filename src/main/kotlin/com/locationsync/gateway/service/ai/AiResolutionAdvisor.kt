package com.locationsync.gateway.service.ai

import com.locationsync.gateway.client.ai.AiConflictData
import com.locationsync.gateway.client.ai.AiResolutionRequest
import com.locationsync.gateway.client.ai.AiServiceClient
import com.locationsync.gateway.kafka.event.ConflictDetectedEvent
import com.locationsync.gateway.metrics.PipelineMetrics
import com.locationsync.gateway.metrics.PipelineMetrics.AiResult
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * Asks the AI service for a prediction when the rule engine has no rule for a conflict.
 *
 * Only FLAG_FOR_REVIEW decisions are sent: explicit rules always win. The prediction is applied
 * only when the AI is at least [confidenceThreshold] confident and predicts an automatic outcome.
 * Any failure (service down, timeout, bad response) keeps the original decision, so the AI service
 * is never on the critical path.
 */
@Singleton
class AiResolutionAdvisor(
    private val client: AiServiceClient,
    @Value("\${location-sync-gateway.ml-prediction.enabled:false}") private val enabled: Boolean,
    @Value("\${ai.models.resolution-predictor.confidence-threshold:0.9}") private val confidenceThreshold: Double,
    private val metrics: PipelineMetrics
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    suspend fun refine(event: ConflictDetectedEvent, decision: ResolutionDecision): ResolutionDecision {
        if (!enabled || decision.outcome != ResolutionOutcome.FLAG_FOR_REVIEW) return decision

        val prediction = try {
            client.predictResolution(event.toAiRequest())
        } catch (e: Exception) {
            logger.warn(
                "AI service unavailable, keeping rule-based decision: conflictId={}, error={}",
                event.conflictId, e.message
            )
            metrics.aiPrediction(AiResult.UNAVAILABLE)
            return decision
        }

        logger.info(
            "AI prediction: conflictId={}, outcome={}, confidence={}",
            event.conflictId, prediction.predictedOutcome, prediction.confidence
        )

        if (prediction.predictedOutcome == ResolutionOutcome.FLAG_FOR_REVIEW ||
            prediction.confidence < confidenceThreshold
        ) {
            metrics.aiPrediction(AiResult.KEPT)
            return decision
        }

        metrics.aiPrediction(AiResult.APPLIED)

        return decision.copy(
            outcome = prediction.predictedOutcome,
            reason = "AI prediction (confidence ${"%.2f".format(prediction.confidence)}): " +
                prediction.reasoning.joinToString("; ").ifBlank { "no reasoning given" },
            ruleApplied = AI_RULE
        )
    }

    private fun ConflictDetectedEvent.toAiRequest() = AiResolutionRequest(
        AiConflictData(
            locationId = locationId,
            fieldType = fieldType.name,
            source = source.name,
            externalValue = externalValue,
            uberallValue = uberallValue,
            qualityScore = qualityScore?.overallScore,
            anomalyScore = anomalyScore,
            confidence = confidence
        )
    )

    companion object {
        const val AI_RULE = "ai-resolution-predictor"
    }
}
