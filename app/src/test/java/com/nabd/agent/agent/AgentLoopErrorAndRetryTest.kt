package com.nabd.agent.agent

import com.nabd.agent.security.ApprovalGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Provider failure handling: what reaches the user, and how many times we retry.
 *
 * Two properties: the provider's error body never leaves the client, and a transient 429/5xx is
 * retried with backoff instead of failing the whole turn.
 */
class AgentLoopErrorAndRetryTest {

    @Test
    fun http500ErrorDoesNotLeakProviderBody() = runBlocking {
        val calls = AtomicInteger()
        val delays = mutableListOf<Long>()
        val loop = loop(
            client(calls, listOf(Step(status = 500, body = "secret-org-id-12345"))),
            delays
        )

        val error = runCatching { loop.run(config, "مرحبا", mutableListOf()) }.exceptionOrNull()

        assertTrue("نوع غير متوقع: $error", error is AgentException)
        val agentError = (error as AgentException).error
        assertTrue("التصنيف غير متوقع: $agentError", agentError is AgentError.Http)
        assertEquals(500, (agentError as AgentError.Http).code)
        assertFalse(
            "تسرّب جسم المزوّد إلى الرسالة: ${error.message}",
            error.message.orEmpty().contains("secret-org-id-12345")
        )
        assertTrue("الرسالة ليست عربية: ${error.message}", error.message.orEmpty().contains("الخدمة"))
        assertEquals("500 قابل لإعادة المحاولة", 3, calls.get())
    }

    @Test
    fun nonRetryable401FailsImmediatelyWithoutRetry() = runBlocking {
        val calls = AtomicInteger()
        val delays = mutableListOf<Long>()
        val loop = loop(
            client(calls, listOf(Step(status = 401, body = "secret-org-id-12345"))),
            delays
        )

        val error = runCatching { loop.run(config, "مرحبا", mutableListOf()) }.exceptionOrNull()

        assertEquals("لا يجوز إعادة المحاولة على 401", 1, calls.get())
        assertTrue("يجب ألا ينتظر", delays.isEmpty())
        assertTrue(error is AgentException)
        assertEquals(AgentError.Http(401), (error as AgentException).error)
        assertTrue(error.message.orEmpty().contains("المفتاح"))
        assertFalse(error.message.orEmpty().contains("secret-org-id-12345"))
    }

    @Test
    fun retriesOn503ThenSucceedsWithBackoff() = runBlocking {
        val calls = AtomicInteger()
        val delays = mutableListOf<Long>()
        val loop = loop(
            client(
                calls,
                listOf(Step(status = 503), Step(status = 503), Step(status = 200, body = okBody))
            ),
            delays
        )

        val result = loop.run(config, "مرحبا", mutableListOf())

        assertEquals("تم", result)
        assertEquals(3, calls.get())
        assertEquals(listOf(500L, 2_000L), delays)
    }

    @Test
    fun respectsRetryAfterHeaderAndClampsExcessiveValues() = runBlocking {
        val shortWait = mutableListOf<Long>()
        val shortLoop = loop(
            client(AtomicInteger(), listOf(Step(status = 429, retryAfter = "3"), Step(status = 200, body = okBody))),
            shortWait
        )
        assertEquals("تم", shortLoop.run(config, "مرحبا", mutableListOf()))
        assertEquals(listOf(3_000L), shortWait)

        val hugeWait = mutableListOf<Long>()
        val hugeLoop = loop(
            client(AtomicInteger(), listOf(Step(status = 429, retryAfter = "99999"), Step(status = 200, body = okBody))),
            hugeWait
        )
        assertEquals("تم", hugeLoop.run(config, "مرحبا", mutableListOf()))
        assertEquals("لم يُقصّ Retry-After المبالغ فيه", listOf(15_000L), hugeWait)
    }

    @Test
    fun networkIoExceptionMapsToArabicNetworkError() = runBlocking {
        val delays = mutableListOf<Long>()
        val loop = loop(throwingClient(IOException("Failed to connect to /10.0.0.1")), delays)

        val error = runCatching { loop.run(config, "مرحبا", mutableListOf()) }.exceptionOrNull()

        assertTrue("نوع غير متوقع: $error", error is AgentException)
        assertEquals(AgentError.Network, (error as AgentException).error)
        assertTrue("الرسالة ليست عربية: ${error.message}", error.message.orEmpty().contains("الشبكة"))
        assertFalse(
            "تسرّب نص إنجليزي: ${error.message}",
            error.message.orEmpty().contains("Failed to connect")
        )
        assertTrue("لا يجوز إعادة المحاولة على فشل الشبكة", delays.isEmpty())
    }

    // ---------- helpers ----------

    private data class Step(val status: Int, val body: String = "", val retryAfter: String? = null)

    private fun loop(client: OkHttpClient, delays: MutableList<Long>): AgentLoop = AgentLoop(
        toolRegistry = ToolRegistry(emptyList()),
        approvalGate = ApprovalGate({ _, _ -> false }, Dispatchers.Unconfined),
        client = client,
        delayMillis = { delays += it }
    )

    private fun client(calls: AtomicInteger, steps: List<Step>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val index = calls.incrementAndGet() - 1
                val step = steps.getOrElse(index) { steps.last() }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(step.status)
                    .message("status")
                    .apply { step.retryAfter?.let { header("Retry-After", it) } }
                    .body(step.body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    private fun throwingClient(error: IOException): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { throw error }.build()

    private companion object {
        val config = AgentLoop.Config(
            baseUrl = "https://api.example.test/v1",
            apiKey = "test-key",
            model = "test-model"
        )

        const val okBody =
            """{"choices":[{"message":{"role":"assistant","content":"تم"}}]}"""
    }
}
