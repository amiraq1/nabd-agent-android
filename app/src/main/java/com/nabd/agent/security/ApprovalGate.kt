package com.nabd.agent.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/** Mandatory Human-In-The-Loop gate. Every tool execution must pass through this. */
class ApprovalGate(
    private val onRequestApproval: suspend (toolName: String, args: Map<String, String>) -> Boolean,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS
) {
    init {
        require(timeoutMillis > 0) { "Approval timeout must be positive" }
    }

    /** Timeout and approval UI errors fail closed; caller cancellation remains cancellation. */
    suspend fun request(toolName: String, args: Map<String, String>): Boolean = try {
        withTimeoutOrNull(timeoutMillis) {
            withContext(mainDispatcher) { onRequestApproval(toolName, args) }
        } ?: false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    companion object {
        /** Single source of truth for the approval deadline; the UI countdown derives from it. */
        const val DEFAULT_TIMEOUT_MILLIS = 120_000L
    }
}
