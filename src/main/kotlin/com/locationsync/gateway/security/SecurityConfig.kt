package com.locationsync.gateway.security

import io.micronaut.context.annotation.Requires
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import jakarta.inject.Singleton

/**
 * Security configuration for Location Sync Gateway.
 *
 * Implements JWT-based authentication and role-based access control (RBAC).
 *
 * Roles:
 * - ROLE_ADMIN: Full access (trigger syncs, manage rules, view all data)
 * - ROLE_VIEWER: Read-only access (view conflicts, decisions, reports)
 * - ROLE_OPERATOR: Moderate access (resolve conflicts, trigger syncs)
 */
@Singleton
@Requires(property = "security.enabled", value = "true", defaultValue = "false")
class SecurityConfig {

    /**
     * API security roles.
     */
    object Roles {
        const val ADMIN = "ROLE_ADMIN"
        const val VIEWER = "ROLE_VIEWER"
        const val OPERATOR = "ROLE_OPERATOR"
    }

    /**
     * API security annotations for controllers.
     *
     * Usage:
     * ```
     * @Secured(SecurityConfig.Roles.ADMIN)
     * @Post("/api/v1/sync/trigger")
     * fun triggerSync() { ... }
     * ```
     */
}

/**
 * JWT token configuration.
 *
 * Configure in application.yml:
 * ```yaml
 * micronaut:
 *   security:
 *     enabled: true
 *     token:
 *       jwt:
 *         signatures:
 *           secret:
 *             generator:
 *               secret: ${JWT_SECRET}
 *         generator:
 *           access-token:
 *             expiration: 3600  # 1 hour
 * ```
 */
@Singleton
@Requires(property = "security.jwt.enabled", value = "true", defaultValue = "false")
class JwtConfig {
    // JWT configuration is handled by Micronaut Security
    // This class exists for future custom JWT logic if needed
}