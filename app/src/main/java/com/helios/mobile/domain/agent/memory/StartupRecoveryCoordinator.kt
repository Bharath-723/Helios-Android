package com.helios.mobile.domain.agent.memory

import com.helios.mobile.domain.repository.TaskExecutionRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Reconciles interrupted non-terminal execution ledger entries safely on application startup.
 * Never executes or replays tools automatically, and bounds automatic pending-response flushes
 * to at most once per request per OS process startup.
 */
class StartupRecoveryCoordinator(
    private val taskExecutionRepository: TaskExecutionRepository,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private val reconcileMutex = Mutex()
    private val autoFlushAttemptedRequestIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var completedOnce = false

    suspend fun reconcileOnStartup(): List<TaskExecutionRecord> {
        if (completedOnce) {
            return emptyList()
        }
        return reconcileMutex.withLock {
            if (completedOnce) {
                return@withLock emptyList()
            }
            val reconciled = taskExecutionRepository.reconcileInterruptedTasks(nowProvider())
            completedOnce = true
            reconciled
        }
    }

    fun claimAutoFlushAttempt(requestId: String): Boolean =
        autoFlushAttemptedRequestIds.add(requestId)
}
