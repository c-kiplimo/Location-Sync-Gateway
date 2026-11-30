package com.locationsync.gateway.connector.oauth

import java.time.Instant

/**
 * Represents an OAuth 2.0 token with expiration tracking.
 */
data class OAuthToken(
    val accessToken: String,
    val refreshToken: String?,
    val tokenType: String = "Bearer",
    val expiresAt: Instant,
    val scope: String?
) {
    /**
     * Check if token is expired or will expire within buffer seconds.
     */
    fun isExpired(bufferSeconds: Long = 300): Boolean {
        val now = Instant.now()
        val expiryWithBuffer = expiresAt.minusSeconds(bufferSeconds)
        return now.isAfter(expiryWithBuffer)
    }

    /**
     * Time remaining until expiration in seconds.
     */
    fun timeToExpiry(): Long {
        val now = Instant.now()
        return java.time.Duration.between(now, expiresAt).seconds
    }
}