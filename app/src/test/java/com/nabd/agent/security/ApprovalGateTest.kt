package com.nabd.agent.security

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
}
