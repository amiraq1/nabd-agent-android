package com.nabd.agent.net

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Awaits an OkHttp [Call] as a cancellable coroutine.
 *
 * `Call.execute()` blocks a thread and ignores coroutine cancellation, so an abandoned turn
 * keeps its socket open until the read timeout fires. This helper cancels the call the moment
 * the coroutine is cancelled, and closes a response that arrives after cancellation (the race
 * window between the `isActive` check and `resume`) so no connection is leaked.
 */
internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation {
        runCatching { cancel() }
    }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (!continuation.isActive) {
                response.close()
                return
            }
            // If cancellation lands between the check above and this resume, the handler below
            // closes the response instead of leaking it.
            continuation.resume(response) { _: Throwable -> response.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            // A cancelled call also surfaces here; by then the coroutine is already done with
            // it, so the failure is intentionally dropped rather than masking the cancellation.
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    })
}

/** Result of a bounded read: the decoded text plus whether the source had more to give. */
internal data class BoundedText(val text: String, val truncated: Boolean)

/**
 * Reads at most [maxBytes] bytes and decodes them as UTF-8.
 *
 * `BufferedSource.readByteArray(n)` throws `EOFException` when the stream is shorter than `n`,
 * so it cannot express "read up to". This reads incrementally into a local buffer, peeking one
 * byte past the limit to detect truncation, so the source is never drained and memory never
 * exceeds `maxBytes + 1`.
 */
internal fun BufferedSource.readUtf8Bounded(maxBytes: Long): BoundedText {
    require(maxBytes > 0L) { "maxBytes must be positive" }
    val buffer = Buffer()
    var total = 0L
    while (total <= maxBytes) {
        val read = read(buffer, maxBytes + 1L - total)
        if (read == -1L) break
        total += read
    }
    return if (total > maxBytes) {
        // Buffer holds maxBytes + 1 bytes here, so this read cannot hit EOF.
        BoundedText(String(buffer.readByteArray(maxBytes), Charsets.UTF_8), truncated = true)
    } else {
        BoundedText(buffer.readUtf8(), truncated = false)
    }
}
