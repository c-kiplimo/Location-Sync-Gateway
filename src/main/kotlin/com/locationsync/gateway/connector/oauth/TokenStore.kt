package com.locationsync.gateway.connector.oauth

import com.locationsync.gateway.model.enums.DataSource

/**
 * Port (interface) for storing and retrieving OAuth tokens.
 */
interface TokenStore {
    /**
     * Store an OAuth token for a data source.
     */
    suspend fun saveToken(source: DataSource, token: OAuthToken)

    /**
     * Retrieve an OAuth token for a data source.
     */
    suspend fun getToken(source: DataSource): OAuthToken?

    /**
     * Delete a token (e.g., on revocation).
     */
    suspend fun deleteToken(source: DataSource)
}