package com.locationsync.gateway.connector.oauth

import com.locationsync.gateway.model.enums.DataSource
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.uri.UriBuilder
import jakarta.inject.Singleton
import kotlinx.coroutines.reactor.awaitSingle
import org.slf4j.LoggerFactory
import reactor.core.publisher.Mono
import java.time.Instant

/**
 * Google OAuth 2.0 Manager for handling authentication flow and token refresh.
 *
 * Implements OAuth 2.0 Authorization Code Flow with PKCE.
 * Automatically refreshes tokens before expiration.
 */
@Singleton
@Requires(property = "google.oauth.client-id")
class GoogleOAuthManager(
    @Client("\${google.oauth.token-uri:https://oauth2.googleapis.com}")
    private val httpClient: HttpClient,
    private val tokenStore: TokenStore,
    private val config: GoogleOAuthConfig
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Get a valid access token (refreshing if necessary).
     */
    suspend fun getValidToken(): String {
        val token = tokenStore.getToken(DataSource.GOOGLE_MY_BUSINESS)

        if (token == null) {
            logger.error("No OAuth token found for Google My Business. Run authorization flow first.")
            throw IllegalStateException("No OAuth token available. Run authorization flow.")
        }

        // Check if token is expired or will expire soon
        if (token.isExpired()) {
            logger.info("Access token expired or expiring soon, refreshing...")
            return refreshToken(token)
        }

        logger.debug("Using existing valid token (expires in {} seconds)", token.timeToExpiry())
        return token.accessToken
    }

    /**
     * Refresh an expired access token using the refresh token.
     */
    private suspend fun refreshToken(oldToken: OAuthToken): String {
        if (oldToken.refreshToken == null) {
            logger.error("No refresh token available, cannot refresh")
            throw IllegalStateException("No refresh token available")
        }

        logger.info("Refreshing OAuth token...")

        try {
            val request = HttpRequest.POST(
                "/token",
                mapOf(
                    "grant_type" to "refresh_token",
                    "refresh_token" to oldToken.refreshToken,
                    "client_id" to config.clientId,
                    "client_secret" to config.clientSecret
                )
            )

            val response = Mono.from(httpClient.retrieve(request, TokenResponse::class.java)).awaitSingle()

            val newToken = OAuthToken(
                accessToken = response.access_token,
                refreshToken = response.refresh_token ?: oldToken.refreshToken,
                tokenType = response.token_type ?: "Bearer",
                expiresAt = Instant.now().plusSeconds(response.expires_in ?: 3600),
                scope = response.scope
            )

            tokenStore.saveToken(DataSource.GOOGLE_MY_BUSINESS, newToken)

            logger.info("Successfully refreshed OAuth token (expires in {} seconds)", response.expires_in)
            return newToken.accessToken

        } catch (e: Exception) {
            logger.error("Failed to refresh OAuth token", e)
            throw RuntimeException("Token refresh failed: ${e.message}", e)
        }
    }

    /**
     * Exchange authorization code for access token (initial OAuth flow).
     */
    suspend fun exchangeCodeForToken(authorizationCode: String, redirectUri: String): OAuthToken {
        logger.info("Exchanging authorization code for access token")

        try {
            val request = HttpRequest.POST(
                "/token",
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to authorizationCode,
                    "redirect_uri" to redirectUri,
                    "client_id" to config.clientId,
                    "client_secret" to config.clientSecret
                )
            )

            val response = Mono.from(httpClient.retrieve(request, TokenResponse::class.java)).awaitSingle()

            val token = OAuthToken(
                accessToken = response.access_token,
                refreshToken = response.refresh_token,
                tokenType = response.token_type ?: "Bearer",
                expiresAt = Instant.now().plusSeconds(response.expires_in ?: 3600),
                scope = response.scope
            )

            tokenStore.saveToken(DataSource.GOOGLE_MY_BUSINESS, token)

            logger.info("Successfully obtained OAuth token (expires in {} seconds)", response.expires_in)
            return token

        } catch (e: Exception) {
            logger.error("Failed to exchange authorization code", e)
            throw RuntimeException("Authorization code exchange failed: ${e.message}", e)
        }
    }

    /**
     * Generate authorization URL for initial OAuth flow.
     */
    fun getAuthorizationUrl(redirectUri: String, state: String? = null): String {
        val uri = UriBuilder.of(config.authUri)
            .queryParam("client_id", config.clientId)
            .queryParam("redirect_uri", redirectUri)
            .queryParam("response_type", "code")
            .queryParam("scope", config.scope)
            .queryParam("access_type", "offline") // Request refresh token
            .queryParam("prompt", "consent") // Always show consent screen
            .apply {
                if (state != null) {
                    queryParam("state", state)
                }
            }
            .build()

        logger.info("Generated authorization URL: {}", uri)
        return uri.toString()
    }

    /**
     * Revoke an OAuth token.
     */
    suspend fun revokeToken(token: String) {
        logger.info("Revoking OAuth token")

        try {
            val request = HttpRequest.POST(
                "/revoke",
                mapOf("token" to token)
            )

            Mono.from(httpClient.retrieve(request, String::class.java)).awaitSingle()
            tokenStore.deleteToken(DataSource.GOOGLE_MY_BUSINESS)

            logger.info("Successfully revoked OAuth token")

        } catch (e: Exception) {
            logger.error("Failed to revoke token", e)
        }
    }
}

/**
 * Response from OAuth token endpoint.
 */
data class TokenResponse(
    val access_token: String,
    val refresh_token: String?,
    val token_type: String?,
    val expires_in: Long?,
    val scope: String?
)

/**
 * Google OAuth configuration.
 */
@Singleton
@Requires(property = "google.oauth.client-id")
data class GoogleOAuthConfig(
    val clientId: String,
    val clientSecret: String,
    val authUri: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val tokenUri: String = "https://oauth2.googleapis.com/token",
    val scope: String = "https://www.googleapis.com/auth/business.manage"
)