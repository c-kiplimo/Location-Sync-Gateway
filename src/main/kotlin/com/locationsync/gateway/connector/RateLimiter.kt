package com.locationsync.gateway.connector

import jakarta.inject.Singleton
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Simple token-bucket rate limiter for API calls.
 *
 * Prevents exceeding API rate limits by throttling requests.
 */
@Singleton
class RateLimiter {

    private val logger = LoggerFactory.getLogger(javaClass)

    // Track last request time per source
    private val lastRequestTimes = ConcurrentHashMap<String, Instant>()

    /**
     * Wait if necessary to respect rate limit.
     *
     * @param source Identifier for rate limit bucket (e.g., "google-mybusiness")
     * @param maxRequestsPerSecond Maximum requests allowed per second
     */
    suspend fun acquire(source: String, maxRequestsPerSecond: Int = 5) {
        val minIntervalMillis = 1000L / maxRequestsPerSecond
        val lastRequest = lastRequestTimes[source]

        if (lastRequest != null) {
            val timeSinceLastRequest = java.time.Duration.between(lastRequest, Instant.now()).toMillis()
            val waitTime = minIntervalMillis - timeSinceLastRequest

            if (waitTime > 0) {
                logger.debug("Rate limiting: waiting {}ms for source {}", waitTime, source)
                delay(waitTime)
            }
        }

        lastRequestTimes[source] = Instant.now()
    }

    /**
     * Reset rate limiter for a source (e.g., after quota reset).
     */
    fun reset(source: String) {
        lastRequestTimes.remove(source)
        logger.info("Reset rate limiter for source: {}", source)
    }
}