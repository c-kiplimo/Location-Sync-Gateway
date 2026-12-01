package com.locationsync.gateway.service.ai

import com.locationsync.gateway.client.ai.AiResolutionPrediction
import com.locationsync.gateway.client.ai.AiServiceClient
import com.locationsync.gateway.kafka.event.ConflictDetectedEvent
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import com.locationsync.gateway.model.enums.DataSource
import com.locationsync.gateway.model.enums.FieldType
import com.locationsync.gateway.metrics.PipelineMetrics
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.UUID

class AiResolutionAdvisorTest {

    private val client = mockk<AiServiceClient>()

    private val event = ConflictDetectedEvent(
        conflictId = UUID.randomUUID().toString(),
        locationId = 1001L,
        fieldType = FieldType.WEBSITE,
        source = DataSource.GOOGLE_MY_BUSINESS,
        externalValue = "https://new.example.com",
        uberallValue = "https://old.example.com",
        confidence = 0.9
    )

    private fun decision(outcome: ResolutionOutcome) = ResolutionDecision(
        conflictId = UUID.fromString(event.conflictId),
        locationId = event.locationId,
        fieldType = event.fieldType.name,
        source = event.source.name,
        externalValue = event.externalValue.toString(),
        uberallValue = event.uberallValue.toString(),
        outcome = outcome,
        reason = "rule reason",
        ruleApplied = if (outcome == ResolutionOutcome.FLAG_FOR_REVIEW) null else "some-rule"
    )

    private val registry = SimpleMeterRegistry()

    private fun advisor(enabled: Boolean = true) = AiResolutionAdvisor(client, enabled, 0.9, PipelineMetrics(registry))

    private fun aiCount(result: String) =
        registry.find("location_sync.ai.predictions").tag("result", result).counter()?.count() ?: 0.0

    @Test
    fun `rule-based decisions are never sent to the AI service`() = runBlocking<Unit> {
        val ruled = decision(ResolutionOutcome.AUTO_REVERT)
        advisor().refine(event, ruled) shouldBe ruled
        coVerify(exactly = 0) { client.predictResolution(any()) }
    }

    @Test
    fun `confident AI prediction resolves a flagged conflict`() = runBlocking<Unit> {
        coEvery { client.predictResolution(any()) } returns
            AiResolutionPrediction(ResolutionOutcome.AUTO_ACCEPT, 0.95, listOf("Website updates are low risk"))

        val result = advisor().refine(event, decision(ResolutionOutcome.FLAG_FOR_REVIEW))

        result.outcome shouldBe ResolutionOutcome.AUTO_ACCEPT
        result.ruleApplied shouldBe AiResolutionAdvisor.AI_RULE
        result.reason shouldBe "AI prediction (confidence 0.95): Website updates are low risk"
        aiCount("applied") shouldBe 1.0
    }

    @Test
    fun `low-confidence AI prediction keeps the conflict flagged`() = runBlocking<Unit> {
        coEvery { client.predictResolution(any()) } returns
            AiResolutionPrediction(ResolutionOutcome.AUTO_ACCEPT, 0.6)

        val flagged = decision(ResolutionOutcome.FLAG_FOR_REVIEW)
        advisor().refine(event, flagged) shouldBe flagged
    }

    @Test
    fun `AI service failure keeps the conflict flagged`() = runBlocking<Unit> {
        coEvery { client.predictResolution(any()) } throws RuntimeException("connection refused")

        val flagged = decision(ResolutionOutcome.FLAG_FOR_REVIEW)
        advisor().refine(event, flagged) shouldBe flagged
        aiCount("unavailable") shouldBe 1.0
    }

    @Test
    fun `disabled advisor does not call the AI service`() = runBlocking<Unit> {
        val flagged = decision(ResolutionOutcome.FLAG_FOR_REVIEW)
        advisor(enabled = false).refine(event, flagged) shouldBe flagged
        coVerify(exactly = 0) { client.predictResolution(any()) }
    }
}
