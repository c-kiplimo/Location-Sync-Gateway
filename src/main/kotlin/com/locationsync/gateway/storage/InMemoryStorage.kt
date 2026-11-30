package com.locationsync.gateway.storage

import com.locationsync.gateway.model.Conflict
import com.locationsync.gateway.model.ResolutionDecision
import com.locationsync.gateway.model.ResolutionOutcome
import com.locationsync.gateway.repository.DataStorage
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory storage for MVP1 and testing.
 *
 * Stores conflicts and decisions in memory. Data is lost on restart.
 * Use PostgreSQLStorage for production deployments.
 */
@Singleton
@Requires(property = "storage.type", value = "in-memory")
class InMemoryStorage : DataStorage {

    private val conflicts = ConcurrentHashMap<UUID, Conflict>()
    private val decisions = ConcurrentHashMap<UUID, ResolutionDecision>()

    /**
     * Store a detected conflict.
     */
    override suspend fun saveConflict(conflict: Conflict) {
        conflicts[conflict.id] = conflict
    }

    /**
     * Get all conflicts.
     */
    override suspend fun getAllConflicts(): List<Conflict> {
        return conflicts.values.toList().sortedByDescending { it.detectedAt }
    }

    /**
     * Get conflicts by location ID.
     */
    override suspend fun getConflictsByLocationId(locationId: Long): List<Conflict> {
        return conflicts.values.filter { it.locationId == locationId }
            .sortedByDescending { it.detectedAt }
    }

    /**
     * Get conflicts by outcome (after resolution).
     */
    override suspend fun getConflictsByOutcome(outcome: ResolutionOutcome): List<Conflict> {
        val decisionsByConflictId = decisions.values.associateBy { it.conflictId }
        return conflicts.values.filter { conflict ->
            decisionsByConflictId[conflict.id]?.outcome == outcome
        }.sortedByDescending { it.detectedAt }
    }

    /**
     * Store a resolution decision.
     */
    override suspend fun saveDecision(decision: ResolutionDecision) {
        decisions[decision.id] = decision
    }

    /**
     * Get all resolution decisions.
     */
    override suspend fun getAllDecisions(): List<ResolutionDecision> {
        return decisions.values.toList().sortedByDescending { it.decidedAt }
    }

    /**
     * Get decision for a specific conflict.
     */
    override suspend fun getDecisionByConflictId(conflictId: UUID): ResolutionDecision? {
        return decisions.values.find { it.conflictId == conflictId }
    }

    /**
     * Clear all data (useful for testing).
     */
    override suspend fun clear() {
        conflicts.clear()
        decisions.clear()
    }
}