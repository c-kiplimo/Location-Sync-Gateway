package com.locationsync.gateway.connector.oauth

import com.locationsync.gateway.model.enums.DataSource
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory token store for development and testing.
 *
 * WARNING: Tokens are lost on restart. Use RedisTokenStore for production.
 */
@Singleton
@Requires(property = "oauth.token-store.type", value = "in-memory")
class InMemoryTokenStore : TokenStore {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val tokens = ConcurrentHashMap<DataSource, OAuthToken>()

    override suspend fun saveToken(source: DataSource, token: OAuthToken) {
        tokens[source] = token
        logger.info(
            "Saved OAuth token for source {}: expiresAt={}, hasRefreshToken={}",
            source,
            token.expiresAt,
            token.refreshToken != null
        )
    }

    override suspend fun getToken(source: DataSource): OAuthToken? {
        val token = tokens[source]
        if (token == null) {
            logger.debug("No token found for source: {}", source)
        }
        return token
    }

    override suspend fun deleteToken(source: DataSource) {
        tokens.remove(source)
        logger.info("Deleted OAuth token for source: {}", source)
    }
}