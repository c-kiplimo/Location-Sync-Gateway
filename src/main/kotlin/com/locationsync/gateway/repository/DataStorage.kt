package com.locationsync.gateway.repository

import com.locationsync.gateway.model.Conflict
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import java.util.UUID

/**
 * Port (interface) for data storage operations.
 *
 * This follows the hexagonal architecture pattern where this interface
 * defines the contract, and implementations (InMemoryStorage, PostgreSQLStorage)
 * are adapters that can be swapped.
 */
interface DataStorage {

    /**
     * Store a detected conflict.
     */
    suspend fun saveConflict(conflict: Conflict)

    /**
     * Get all conflicts, sorted by detection time (newest first).
     */
    suspend fun getAllConflicts(): List<Conflict>

    /**
     * Get conflicts by location ID.
     */
    suspend fun getConflictsByLocationId(locationId: Long): List<Conflict>

    /**
     * Get conflicts by resolution outcome.
     */
    suspend fun getConflictsByOutcome(outcome: ResolutionOutcome): List<Conflict>

    /**
     * Store a resolution decision.
     */
    suspend fun saveDecision(decision: ResolutionDecision)

    /**
     * Get all resolution decisions, sorted by decision time (newest first).
     */
    suspend fun getAllDecisions(): List<ResolutionDecision>

    /**
     * Get decision for a specific conflict.
     */
    suspend fun getDecisionByConflictId(conflictId: UUID): ResolutionDecision?

    /**
     * Clear all data (useful for testing).
     */
    suspend fun clear()
}