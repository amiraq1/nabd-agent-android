package com.nabd.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRequestTest {
    @Test
    fun cancellationIsPropagatedWithoutReportingAnError() = runBlocking {
        val cancellation = CancellationException("screen scope cancelled")
        var reportedError: Exception? = null

        val actual = try {
            runAgentRequestWithErrorReporting(
                request = { throw cancellation },
                onError = { reportedError = it }
            )
            null
        } catch (error: CancellationException) {
            error
        }

        assertSame(cancellation, actual)
        assertNull(reportedError)
    }

    @Test
    fun ordinaryFailureIsReportedAndReturnsNull() = runBlocking {
        val failure = IllegalStateException("request failed")
        var reportedError: Exception? = null

        val result = runAgentRequestWithErrorReporting(
            request = { throw failure },
            onError = { reportedError = it }
        )

        assertNull(result)
        assertSame(failure, reportedError)
        assertTrue(reportedError is IllegalStateException)
    }
}
