package com.nabd.agent.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalGateTest {
    @Test
    fun explicitApprovalIsAccepted() = runBlocking {
        val gate = ApprovalGate({ _, _ -> true }, Dispatchers.Unconfined)
        assertTrue(gate.request("fetch_url", mapOf("url" to "https://example.com")))
    }

    @Test
    fun explicitRejectionIsRejected() = runBlocking {
        val gate = ApprovalGate({ _, _ -> false }, Dispatchers.Unconfined)
        assertFalse(gate.request("tavily_search", mapOf("query" to "test")))
    }

    @Test
    fun callbackFailureFailsClosed() = runBlocking {
        val gate = ApprovalGate({ _, _ -> error("approval UI unavailable") }, Dispatchers.Unconfined)
        assertFalse(gate.request("fetch_url", emptyMap()))
    }

    @Test
    fun approvalTimeoutFailsClosed() = runBlocking {
        val gate = ApprovalGate(
            onRequestApproval = { _, _ ->
                delay(1_000)
                true
            },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 20
        )
        assertFalse(gate.request("fetch_url", emptyMap()))
    }

    @Test
    fun callerCancellationIsPropagatedAndCannotApprove() = runBlocking {
        val gate = ApprovalGate(
            onRequestApproval = { _, _ -> awaitCancellation() },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 10_000
        )
        val request = async { gate.request("fetch_url", emptyMap()) }
        yield()
        val cancellation = CancellationException("caller cancelled")
        request.cancel(cancellation)

        try {
            request.await()
            throw AssertionError("Expected caller cancellation")
        } catch (actual: CancellationException) {
            assertEquals("caller cancelled", actual.message)
        }
    }
}
