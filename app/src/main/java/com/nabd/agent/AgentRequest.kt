package com.nabd.agent

import kotlinx.coroutines.CancellationException

/** Reports request failures to the UI without turning cooperative cancellation into an error. */
internal suspend fun <T> runAgentRequestWithErrorReporting(
    request: suspend () -> T,
    onError: (Exception) -> Unit
): T? = try {
    request()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    onError(error)
    null
}
