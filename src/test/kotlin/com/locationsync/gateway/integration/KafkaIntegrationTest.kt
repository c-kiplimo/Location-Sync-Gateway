package com.locationsync.gateway.integration

import com.locationsync.gateway.kafka.event.Address
import com.locationsync.gateway.kafka.event.Coordinates
import com.locationsync.gateway.kafka.event.LocationSnapshotEvent
import com.locationsync.gateway.kafka.event.SnapshotPayload
import com.locationsync.gateway.kafka.producer.LocationEventProducerService
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import com.locationsync.gateway.model.enums.DataSource
import com.locationsync.gateway.repository.DataStorage
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.KafkaContainer
import org.testcontainers.utility.DockerImageName
import java.time.Instant

/**
 * End-to-end test of the Kafka pipeline against a real broker (Testcontainers):
 * snapshot published -> SnapshotConsumer detects conflicts -> location.conflicts ->
 * ConflictConsumer resolves and stores the decision.
 *
 * Storage is in-memory (see application-test.yml), so this never touches a real database.
 */
@MicronautTest(environments = ["test"])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Kafka Integration Tests")
class KafkaIntegrationTest : TestPropertyProvider {

    private val kafka = KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.5.0"))

    // Called before the application context starts, so the container must be started here.
    override fun getProperties(): Map<String, String> {
        kafka.start()
        return mapOf(
            "kafka.enabled" to "true",
            "kafka.bootstrap.servers" to kafka.bootstrapServers
        )
    }

    @AfterAll
    fun stopKafka() = kafka.stop()

    @Inject
    lateinit var producerService: LocationEventProducerService

    @Inject
    lateinit var storage: DataStorage

    @Test
    fun `phone change from Google is resolved as AUTO_REVERT end to end`() = runBlocking<Unit> {
        // Uberall holds +254712345678 for location 1001; Google reports a different number.
        producerService.sendSnapshot(snapshot(locationId = 1001L, phone = "+254799999999"))

        val decision = awaitDecision(locationId = 1001L, fieldType = "PHONE")

        decision.outcome shouldBe ResolutionOutcome.AUTO_REVERT
        decision.ruleApplied shouldBe "google-phone-hq-override"
        storage.getConflictsByLocationId(1001L).any { it.fieldType == "PHONE" } shouldBe true
    }

    @Test
    fun `snapshot with only optional fields missing is processed`() = runBlocking<Unit> {
        // Location 1004 in Uberall has phone +254777777777; send a different one with nothing else.
        producerService.sendSnapshot(
            snapshot(locationId = 1004L, phone = "+254711111111", minimal = true)
        )

        awaitDecision(locationId = 1004L, fieldType = "PHONE").outcome shouldBe ResolutionOutcome.AUTO_REVERT
    }

    @Test
    fun `events carry unique message IDs and the given correlation ID`() {
        val a = snapshot(1005L, "+254744444444")
        val b = snapshot(1005L, "+254744444444")
        a.messageId shouldNotBe b.messageId

        val correlated = a.copy(correlationId = "corr-123")
        correlated.correlationId shouldBe "corr-123"
    }

    private suspend fun awaitDecision(locationId: Long, fieldType: String): ResolutionDecision =
        withTimeout(30_000) {
            while (true) {
                storage.getAllDecisions()
                    .firstOrNull { it.locationId == locationId && it.fieldType == fieldType }
                    ?.let { return@withTimeout it }
                delay(250)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private fun snapshot(locationId: Long, phone: String, minimal: Boolean = false) = LocationSnapshotEvent(
        source = DataSource.GOOGLE_MY_BUSINESS,
        payload = SnapshotPayload(
            locationId = locationId,
            name = "Test Location",
            coordinates = if (minimal) null else Coordinates(-1.286389, 36.817223),
            address = if (minimal) null else Address(
                street = "123 Test Street",
                city = "Nairobi",
                state = "Nairobi County",
                postalCode = "00100",
                country = "Kenya"
            ),
            phone = phone,
            openingHours = null,
            categories = null,
            website = null,
            description = null,
            temporaryClosure = null
        ),
        timestamp = Instant.now()
    )
}
