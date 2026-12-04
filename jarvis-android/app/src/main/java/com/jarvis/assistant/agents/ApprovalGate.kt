package com.jarvis.assistant.agents

import com.jarvis.assistant.domain.model.SensitiveActionRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

enum class ApprovalDecision {
    APPROVED,
    REJECTED,
    CANCELLED
}

/**
 * Suspends agent execution cleanly until the user explicitly Approves, Rejects, or Cancels
 * a sensitive or externally visible action. Supports multiple concurrent agents via an ordered queue.
 */
class ApprovalGate {

    private val lock = Any()
    private val queue = ArrayDeque<SensitiveActionRequest>()
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<ApprovalDecision>>()

    private val _currentPending = MutableStateFlow<SensitiveActionRequest?>(null)
    val currentPending: StateFlow<SensitiveActionRequest?> = _currentPending.asStateFlow()

    suspend fun requestApproval(request: SensitiveActionRequest): ApprovalDecision {
        val deferred = CompletableDeferred<ApprovalDecision>()
        waiters[request.id] = deferred
        synchronized(lock) {
            queue.addLast(request)
            _currentPending.value = queue.firstOrNull()
        }
        return try {
            deferred.await()
        } finally {
            waiters.remove(request.id)
            synchronized(lock) {
                queue.removeAll { it.id == request.id }
                _currentPending.value = queue.firstOrNull()
            }
        }
    }

    fun resolve(requestId: String, decision: ApprovalDecision) {
        waiters[requestId]?.complete(decision)
    }

    fun cancelForRun(runId: String) {
        val matchingIds = synchronized(lock) {
            queue.filter { it.runId == runId }.map { it.id }
        }
        matchingIds.forEach { reqId ->
            waiters[reqId]?.complete(ApprovalDecision.CANCELLED)
        }
    }
}
