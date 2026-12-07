package com.locationsync.gateway.kafka.consumer

import com.locationsync.gateway.metrics.PipelineMetrics
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micronaut.json.JsonMapper
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class KafkaErrorHandlerTest {

    data class Ping(val id: Int = 0)

    private lateinit var dlq: DeadLetterQueueHandler
    private lateinit var handler: KafkaErrorHandler

    @BeforeEach
    fun setup() {
        dlq = mockk()
        every { dlq.send(any(), any(), any()) } just runs
        handler = KafkaErrorHandler(dlq, JsonMapper.createDefault(), PipelineMetrics(SimpleMeterRegistry()))
    }

    private fun record(value: String) = ConsumerRecord<String, String>("location.snapshots", 0, 7L, "k", value)

    @Test
    fun `processes a valid message once`() = runBlocking<Unit> {
        var calls = 0
        handler.process(record("""{"id":1}"""), Ping::class.java) { calls++ } shouldBe true
        calls shouldBe 1
        verify(exactly = 0) { dlq.send(any(), any(), any()) }
    }

    @Test
    fun `sends malformed JSON to DLQ without calling the handler`() = runBlocking<Unit> {
        var calls = 0
        handler.process(record("{invalid json"), Ping::class.java) { calls++ } shouldBe false
        calls shouldBe 0
        verify(exactly = 1) { dlq.send(match { it.value() == "{invalid json" }, any(), 1) }
    }

    @Test
    fun `retries a transient failure and succeeds`() = runBlocking<Unit> {
        var calls = 0
        val ok = handler.process(record("""{"id":1}"""), Ping::class.java) {
            calls++
            if (calls < 3) throw java.io.IOException("db blip")
        }
        ok shouldBe true
        calls shouldBe 3
        verify(exactly = 0) { dlq.send(any(), any(), any()) }
    }

    @Test
    fun `sends to DLQ after exhausting retries`() = runBlocking<Unit> {
        var calls = 0
        handler.process(record("""{"id":1}"""), Ping::class.java) {
            calls++
            throw java.io.IOException("still down")
        } shouldBe false
        calls shouldBe KafkaErrorHandler.MAX_ATTEMPTS
        verify(exactly = 1) { dlq.send(any(), any(), KafkaErrorHandler.MAX_ATTEMPTS) }
    }

    @Test
    fun `does not retry non-retryable errors`() = runBlocking<Unit> {
        var calls = 0
        handler.process(record("""{"id":1}"""), Ping::class.java) {
            calls++
            throw IllegalArgumentException("bad data")
        } shouldBe false
        calls shouldBe 1
        verify(exactly = 1) { dlq.send(any(), any(), 1) }
    }
}
