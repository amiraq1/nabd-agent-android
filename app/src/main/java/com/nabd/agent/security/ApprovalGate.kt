package com.nabd.agent.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Mandatory Human-In-The-Loop gate. Every tool execution must pass through this. */
class ApprovalGate(
    private val onRequestApproval: suspend (toolName: String, args: Map<String, String>) -> Boolean,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
) {
    /** Suspends until the user explicitly approves or rejects. Any approval error is a rejection. */
    suspend fun request(toolName: String, args: Map<String, String>): Boolean = try {
        withContext(mainDispatcher) { onRequestApproval(toolName, args) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}
