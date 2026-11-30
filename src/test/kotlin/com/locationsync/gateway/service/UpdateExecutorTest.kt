package com.locationsync.gateway.service

import com.locationsync.gateway.connector.UberallApiClient
import com.locationsync.gateway.connector.UberallApiException
import com.locationsync.gateway.connector.UberallLocation
import com.locationsync.gateway.connector.UberallSyncResponse
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.*

/**
 * Unit tests for UpdateExecutor.
 */
class UpdateExecutorTest {

    private lateinit var uberallApiClient: UberallApiClient
    private lateinit var updateExecutor: UpdateExecutor

    @BeforeEach
    fun setup() {
        uberallApiClient = mockk()
        updateExecutor = UpdateExecutor(
            uberallApiClient = uberallApiClient,
            enableParallelUpdates = true,
            batchSize = 50
        )
    }

    @Test
    fun `should execute AUTO_ACCEPT decision successfully`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "PHONE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "+1-555-0100",
            uberallValue = "+1-555-0199",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        val mockLocation = UberallLocation(
            id = 12345L,
            name = "Test Location",
            streetAndNumber = null,
            addressExtra = null,
            zip = null,
            city = null,
            province = null,
            country = null,
            lat = null,
            lng = null,
            phone = "+1-555-0100",
            website = null,
            email = null,
            openingHours = null,
            categories = null,
            businessId = null,
            updatedAt = Instant.now(),
            additionalFields = null
        )

        coEvery {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = mapOf("phone" to "+1-555-0100"),
                idempotencyKey = decision.id.toString()
            )
        } returns mockLocation

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertTrue(result.success)
        assertEquals("AUTO_ACCEPT", result.action)
        assertFalse(result.skipped)
        assertNull(result.errorMessage)

        coVerify {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = mapOf("phone" to "+1-555-0100"),
                idempotencyKey = decision.id.toString()
            )
        }
    }

    @Test
    fun `should execute AUTO_REVERT decision successfully`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "PHONE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "+1-555-0100",
            uberallValue = "+1-555-0199",
            outcome = ResolutionOutcome.AUTO_REVERT,
            reason = "Test reason"
        )

        val mockSyncResponse = UberallSyncResponse(
            status = "PENDING",
            syncId = "sync-123",
            message = "Sync triggered",
            triggeredAt = Instant.now()
        )

        coEvery {
            uberallApiClient.triggerSync(
                locationId = 12345L,
                idempotencyKey = decision.id.toString()
            )
        } returns mockSyncResponse

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertTrue(result.success)
        assertEquals("AUTO_REVERT", result.action)
        assertFalse(result.skipped)
        assertNull(result.errorMessage)

        coVerify {
            uberallApiClient.triggerSync(
                locationId = 12345L,
                idempotencyKey = decision.id.toString()
            )
        }
    }

    @Test
    fun `should skip FLAG_FOR_REVIEW decision`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "PHONE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "+1-555-0100",
            uberallValue = "+1-555-0199",
            outcome = ResolutionOutcome.FLAG_FOR_REVIEW,
            reason = "Test reason"
        )

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertTrue(result.success)
        assertTrue(result.skipped)
        assertNull(result.action)
        assertNull(result.errorMessage)

        // Verify no API calls were made
        coVerify(exactly = 0) {
            uberallApiClient.updateLocation(any(), any(), any())
            uberallApiClient.triggerSync(any(), any())
        }
    }

    @Test
    fun `should handle UberallApiException gracefully`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "PHONE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "+1-555-0100",
            uberallValue = "+1-555-0199",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        coEvery {
            uberallApiClient.updateLocation(any(), any(), any())
        } throws UberallApiException("API error", null, 500)

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertFalse(result.success)
        assertFalse(result.skipped)
        assertEquals("API error", result.errorMessage)
        assertEquals("UberallApiException", result.errorType)
        assertEquals(500, result.statusCode)
    }

    @Test
    fun `should handle generic exceptions gracefully`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "PHONE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "+1-555-0100",
            uberallValue = "+1-555-0199",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        coEvery {
            uberallApiClient.updateLocation(any(), any(), any())
        } throws RuntimeException("Unexpected error")

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertFalse(result.success)
        assertFalse(result.skipped)
        assertEquals("Unexpected error", result.errorMessage)
        assertEquals("RuntimeException", result.errorType)
        assertNull(result.statusCode)
    }

    @Test
    fun `should execute batch of decisions successfully`() = runBlocking<Unit> {
        // Given
        val decisions = listOf(
            ResolutionDecision(
                conflictId = UUID.randomUUID(),
                locationId = 12345L,
                fieldType = "PHONE",
                source = "GOOGLE_MY_BUSINESS",
                externalValue = "+1-555-0100",
                uberallValue = "+1-555-0199",
                outcome = ResolutionOutcome.AUTO_ACCEPT,
                reason = "Test reason"
            ),
            ResolutionDecision(
                conflictId = UUID.randomUUID(),
                locationId = 67890L,
                fieldType = "WEBSITE",
                source = "GOOGLE_MY_BUSINESS",
                externalValue = "https://example.com",
                uberallValue = "https://old.com",
                outcome = ResolutionOutcome.AUTO_ACCEPT,
                reason = "Test reason"
            ),
            ResolutionDecision(
                conflictId = UUID.randomUUID(),
                locationId = 11111L,
                fieldType = "EMAIL",
                source = "GOOGLE_MY_BUSINESS",
                externalValue = "new@example.com",
                uberallValue = "old@example.com",
                outcome = ResolutionOutcome.FLAG_FOR_REVIEW,
                reason = "Test reason"
            )
        )

        coEvery {
            uberallApiClient.updateLocation(any(), any(), any())
        } returns UberallLocation(
            id = 0L,
            name = null,
            streetAndNumber = null,
            addressExtra = null,
            zip = null,
            city = null,
            province = null,
            country = null,
            lat = null,
            lng = null,
            phone = null,
            website = null,
            email = null,
            openingHours = null,
            categories = null,
            businessId = null,
            updatedAt = Instant.now(),
            additionalFields = null
        )

        // When
        val results = updateExecutor.executeBatch(decisions)

        // Then
        assertEquals(3, results.size)
        assertEquals(2, results.count { it.success && !it.skipped })
        assertEquals(1, results.count { it.skipped })
    }

    @Test
    fun `should handle mixed success and failure in batch`() = runBlocking<Unit> {
        // Given
        val decision1 = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "PHONE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "+1-555-0100",
            uberallValue = "+1-555-0199",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        val decision2 = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 67890L,
            fieldType = "WEBSITE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "https://example.com",
            uberallValue = "https://old.com",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        val decisions = listOf(decision1, decision2)

        // First call succeeds, second fails
        coEvery {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = any(),
                idempotencyKey = any()
            )
        } returns UberallLocation(
            id = 12345L,
            name = null,
            streetAndNumber = null,
            addressExtra = null,
            zip = null,
            city = null,
            province = null,
            country = null,
            lat = null,
            lng = null,
            phone = "+1-555-0100",
            website = null,
            email = null,
            openingHours = null,
            categories = null,
            businessId = null,
            updatedAt = Instant.now(),
            additionalFields = null
        )

        coEvery {
            uberallApiClient.updateLocation(
                locationId = 67890L,
                fields = any(),
                idempotencyKey = any()
            )
        } throws UberallApiException("API error", null, 500)

        // When
        val results = updateExecutor.executeBatch(decisions)

        // Then
        assertEquals(2, results.size)
        assertEquals(1, results.count { it.success })
        assertEquals(1, results.count { !it.success })
    }

    @Test
    fun `should return empty list for empty batch`() = runBlocking<Unit> {
        // When
        val results = updateExecutor.executeBatch(emptyList())

        // Then
        assertTrue(results.isEmpty())
    }

    @Test
    fun `should update website field correctly`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "WEBSITE",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "https://example.com",
            uberallValue = "https://old.com",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        coEvery {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = mapOf("website" to "https://example.com"),
                idempotencyKey = decision.id.toString()
            )
        } returns UberallLocation(
            id = 12345L,
            name = null,
            streetAndNumber = null,
            addressExtra = null,
            zip = null,
            city = null,
            province = null,
            country = null,
            lat = null,
            lng = null,
            phone = null,
            website = "https://example.com",
            email = null,
            openingHours = null,
            categories = null,
            businessId = null,
            updatedAt = Instant.now(),
            additionalFields = null
        )

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertTrue(result.success)

        coVerify {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = mapOf("website" to "https://example.com"),
                idempotencyKey = decision.id.toString()
            )
        }
    }

    @Test
    fun `should update email field correctly`() = runBlocking<Unit> {
        // Given
        val decision = ResolutionDecision(
            conflictId = UUID.randomUUID(),
            locationId = 12345L,
            fieldType = "EMAIL",
            source = "GOOGLE_MY_BUSINESS",
            externalValue = "new@example.com",
            uberallValue = "old@example.com",
            outcome = ResolutionOutcome.AUTO_ACCEPT,
            reason = "Test reason"
        )

        coEvery {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = mapOf("email" to "new@example.com"),
                idempotencyKey = decision.id.toString()
            )
        } returns UberallLocation(
            id = 12345L,
            name = null,
            streetAndNumber = null,
            addressExtra = null,
            zip = null,
            city = null,
            province = null,
            country = null,
            lat = null,
            lng = null,
            phone = null,
            website = null,
            email = "new@example.com",
            openingHours = null,
            categories = null,
            businessId = null,
            updatedAt = Instant.now(),
            additionalFields = null
        )

        // When
        val result = updateExecutor.execute(decision)

        // Then
        assertTrue(result.success)

        coVerify {
            uberallApiClient.updateLocation(
                locationId = 12345L,
                fields = mapOf("email" to "new@example.com"),
                idempotencyKey = decision.id.toString()
            )
        }
    }
}
