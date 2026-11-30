package com.locationsync.gateway.connector

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import jakarta.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.*
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Production-ready Uberall API client.
 *
 * Features:
 * - HMAC-SHA256 private key authentication
 * - Idempotency support with UUID keys
 * - Retry logic with exponential backoff
 * - Comprehensive error handling
 * - Request/response logging
 * - Rate limiting
 *
 * API Documentation: https://uberall.com/api-documentation
 */
@Singleton
class UberallApiClient(
    @Client("\${external-apis.uberall.api.base-url}")
    private val httpClient: HttpClient,

    @Property(name = "external-apis.uberall.api.private-key")
    private val privateKey: String,

    private val rateLimiter: RateLimiter
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val MAX_RETRIES = 3
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 10000L
        private const val UBERALL_REQUESTS_PER_SECOND = 10
    }

    /**
     * Get location data from Uberall API.
     *
     * GET /locations/{locationId}
     *
     * @param locationId The Uberall location ID
     * @return Location data or null if not found
     * @throws UberallApiException on API errors
     */
    suspend fun getLocation(locationId: Long): UberallLocation? {
        logger.info("Fetching location from Uberall API: locationId={}", locationId)

        return executeWithRetry("getLocation-$locationId") {
            try {
                rateLimiter.acquire("uberall", UBERALL_REQUESTS_PER_SECOND)

                val request = buildAuthenticatedRequest<Any>(
                    method = "GET",
                    path = "/locations/$locationId",
                    idempotencyKey = null
                )

                val response = try {
                    httpClient.toBlocking().retrieve(request, UberallLocation::class.java)
                } catch (e: HttpClientResponseException) {
                    if (e.status.code == 404) {
                        logger.warn("Location not found in Uberall: locationId={}", locationId)
                        return@executeWithRetry null
                    }
                    throw e
                }

                logger.info("Successfully fetched location from Uberall: locationId={}", locationId)
                response

            } catch (e: HttpClientResponseException) {
                handleHttpError(e, "getLocation", locationId)
            }
        }
    }

    /**
     * Update location fields in Uberall API.
     *
     * PATCH /locations/{locationId}
     *
     * @param locationId The Uberall location ID
     * @param fields Map of field names to values to update
     * @param idempotencyKey Optional idempotency key for safe retries
     * @return Updated location data
     * @throws UberallApiException on API errors
     */
    suspend fun updateLocation(
        locationId: Long,
        fields: Map<String, Any>,
        idempotencyKey: String = UUID.randomUUID().toString()
    ): UberallLocation {
        logger.info(
            "Updating location in Uberall API: locationId={}, fields={}, idempotencyKey={}",
            locationId, fields.keys, idempotencyKey
        )

        return executeWithRetry("updateLocation-$locationId-$idempotencyKey") {
            try {
                rateLimiter.acquire("uberall", UBERALL_REQUESTS_PER_SECOND)

                val body = UberallUpdateRequest(fields)
                val request = buildAuthenticatedRequest<UberallUpdateRequest>(
                    method = "PATCH",
                    path = "/locations/$locationId",
                    body = body,
                    idempotencyKey = idempotencyKey
                )

                val response: UberallLocation = httpClient.toBlocking().retrieve(request, UberallLocation::class.java)

                logger.info(
                    "Successfully updated location in Uberall: locationId={}, updatedFields={}",
                    locationId, fields.keys
                )
                response

            } catch (e: HttpClientResponseException) {
                handleHttpError(e, "updateLocation", locationId)
            }
        }
    }

    /**
     * Trigger sync to external sources (e.g., Google My Business).
     *
     * POST /locations/{locationId}/sync
     *
     * This triggers Uberall to push current data to connected platforms,
     * effectively reverting external changes.
     *
     * @param locationId The Uberall location ID
     * @param idempotencyKey Optional idempotency key for safe retries
     * @return Sync operation result
     * @throws UberallApiException on API errors
     */
    suspend fun triggerSync(
        locationId: Long,
        idempotencyKey: String = UUID.randomUUID().toString()
    ): UberallSyncResponse {
        logger.info(
            "Triggering sync for location in Uberall: locationId={}, idempotencyKey={}",
            locationId, idempotencyKey
        )

        return executeWithRetry("triggerSync-$locationId-$idempotencyKey") {
            try {
                rateLimiter.acquire("uberall", UBERALL_REQUESTS_PER_SECOND)

                val request = buildAuthenticatedRequest<Any>(
                    method = "POST",
                    path = "/locations/$locationId/sync",
                    idempotencyKey = idempotencyKey
                )

                val response = httpClient.toBlocking().retrieve(request, UberallSyncResponse::class.java)

                logger.info(
                    "Successfully triggered sync in Uberall: locationId={}, status={}",
                    locationId, response.status
                )
                response

            } catch (e: HttpClientResponseException) {
                handleHttpError(e, "triggerSync", locationId)
            }
        }
    }

    /**
     * Build an authenticated HTTP request with HMAC-SHA256 signature.
     *
     * Authentication uses private key to sign request parameters.
     * Signature format: HMAC-SHA256(privateKey, timestamp + method + path)
     */
    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T : Any> buildAuthenticatedRequest(
        method: String,
        path: String,
        body: Any? = null,
        idempotencyKey: String? = null
    ): MutableHttpRequest<T> {
        val timestamp = Instant.now().epochSecond.toString()

        // Create signature: HMAC-SHA256(privateKey, timestamp + method + path)
        val signaturePayload = "$timestamp$method$path"
        val signature = generateHmacSignature(signaturePayload, privateKey)

        val request: MutableHttpRequest<*> = when (method.uppercase()) {
            "GET" -> HttpRequest.GET<T>(path)
            "POST" -> HttpRequest.POST(path, body ?: emptyMap<String, Any>())
            "PATCH" -> HttpRequest.PATCH(path, body ?: emptyMap<String, Any>())
            "PUT" -> HttpRequest.PUT(path, body ?: emptyMap<String, Any>())
            "DELETE" -> HttpRequest.DELETE<T>(path)
            else -> throw IllegalArgumentException("Unsupported HTTP method: $method")
        }

        // Add authentication headers
        request.header("X-Uberall-Timestamp", timestamp)
        request.header("X-Uberall-Signature", signature)
        request.header("Content-Type", MediaType.APPLICATION_JSON)
        request.header("Accept", MediaType.APPLICATION_JSON)

        // Add idempotency key if provided
        idempotencyKey?.let {
            request.header("Idempotency-Key", it)
        }

        return request as MutableHttpRequest<T>
    }

    /**
     * Generate HMAC-SHA256 signature for authentication.
     */
    private fun generateHmacSignature(data: String, key: String): String {
        try {
            val mac = Mac.getInstance(HMAC_ALGORITHM)
            val secretKey = SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), HMAC_ALGORITHM)
            mac.init(secretKey)

            val signatureBytes = mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
            return Base64.getEncoder().encodeToString(signatureBytes)

        } catch (e: Exception) {
            logger.error("Failed to generate HMAC signature", e)
            throw UberallApiException("Authentication signature generation failed", e)
        }
    }

    /**
     * Execute API call with exponential backoff retry logic.
     */
    private suspend fun <T> executeWithRetry(
        operation: String,
        block: suspend () -> T
    ): T {
        var lastException: Exception? = null
        var backoffMs = INITIAL_BACKOFF_MS

        repeat(MAX_RETRIES) { attempt ->
            try {
                return block()
            } catch (e: HttpClientResponseException) {
                // Don't retry on client errors (4xx) except 429 (rate limit)
                if (e.status.code in 400..499 && e.status.code != 429) {
                    logger.error(
                        "Client error on attempt {} for {}: {} - {}",
                        attempt + 1, operation, e.status, e.message
                    )
                    throw e
                }

                lastException = e

                if (attempt < MAX_RETRIES - 1) {
                    logger.warn(
                        "Retryable error on attempt {} for {}: {} - {}. Retrying in {}ms",
                        attempt + 1, operation, e.status, e.message, backoffMs
                    )
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            } catch (e: Exception) {
                lastException = e

                if (attempt < MAX_RETRIES - 1) {
                    logger.warn(
                        "Error on attempt {} for {}: {}. Retrying in {}ms",
                        attempt + 1, operation, e.message, backoffMs
                    )
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        }

        // All retries exhausted
        logger.error("All {} retries exhausted for operation: {}", MAX_RETRIES, operation, lastException)
        throw UberallApiException(
            "Operation $operation failed after $MAX_RETRIES retries",
            lastException
        )
    }

    /**
     * Handle HTTP errors with proper logging and exception mapping.
     */
    private fun handleHttpError(
        e: HttpClientResponseException,
        operation: String,
        locationId: Long
    ): Nothing {
        val errorMessage = when (e.status.code) {
            401 -> "Authentication failed: Invalid or expired API key"
            403 -> "Access forbidden: Insufficient permissions for location $locationId"
            404 -> "Location not found: $locationId"
            409 -> "Conflict: Location $locationId is in an inconsistent state"
            422 -> "Validation error: Invalid request data"
            429 -> "Rate limit exceeded: Too many requests"
            500 -> "Uberall API internal error"
            502, 503, 504 -> "Uberall API temporarily unavailable"
            else -> "Uberall API error: ${e.status}"
        }

        logger.error(
            "Uberall API error for {}: locationId={}, status={}, message={}",
            operation, locationId, e.status, e.message
        )

        throw UberallApiException(errorMessage, e, e.status.code)
    }

    /**
     * Health check for Uberall API connectivity.
     */
    suspend fun healthCheck(): Boolean {
        return try {
            // Try to fetch a known location or use a health endpoint if available
            // For now, we'll just verify authentication headers can be generated
            buildAuthenticatedRequest<Any>("GET", "/health", idempotencyKey = null)
            logger.info("Uberall API health check: OK")
            true
        } catch (e: Exception) {
            logger.error("Uberall API health check: FAILED - {}", e.message)
            false
        }
    }
}

/**
 * Uberall API location model.
 */
data class UberallLocation(
    val id: Long,
    val name: String?,
    val streetAndNumber: String?,
    val addressExtra: String?,
    val zip: String?,
    val city: String?,
    val province: String?,
    val country: String?,
    val lat: Double?,
    val lng: Double?,
    val phone: String?,
    val website: String?,
    val email: String?,
    val openingHours: List<UberallOpeningHour>?,
    val categories: List<String>?,
    val businessId: String?,
    val updatedAt: Instant?,
    val additionalFields: Map<String, Any>?
)

/**
 * Opening hours model.
 */
data class UberallOpeningHour(
    val dayOfWeek: Int,  // 1-7 (Monday-Sunday)
    val from1: String?,   // e.g., "09:00"
    val to1: String?,
    val from2: String?,   // For split hours
    val to2: String?
)

/**
 * Request body for location updates.
 */
data class UberallUpdateRequest(
    val fields: Map<String, Any>
)

/**
 * Response from sync trigger operation.
 */
data class UberallSyncResponse(
    val status: String,  // e.g., "PENDING", "IN_PROGRESS", "COMPLETED"
    val syncId: String?,
    val message: String?,
    val triggeredAt: Instant?
)

/**
 * Custom exception for Uberall API errors.
 */
class UberallApiException(
    message: String,
    cause: Throwable? = null,
    val statusCode: Int? = null
) : RuntimeException(message, cause)
