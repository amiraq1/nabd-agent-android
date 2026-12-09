package com.nabd.agent.agent

import com.nabd.agent.security.ApprovalGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AgentLoopHistoryTest {
    @Test
    fun networkFailureRollsBackOnlyCurrentTurn() = runBlocking {
        val previous = JsonObject(mapOf("role" to JsonPrimitive("assistant"), "content" to JsonPrimitive("سابق")))
        val history = mutableListOf(previous)
        val client = OkHttpClient.Builder()
            .addInterceptor { throw IOException("offline") }
            .build()

        val error = runCatching { loop(client).run(config, "رسالة جديدة", history) }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("offline", error?.message)
        assertEquals(listOf(previous), history)
    }

    @Test
    fun invalidJsonResponseRollsBackOnlyCurrentTurn() = runBlocking {
        val previous = JsonObject(mapOf("role" to JsonPrimitive("assistant"), "content" to JsonPrimitive("سابق")))
        val history = mutableListOf(previous)
        val client = responseClient("not-json")

        val error = runCatching { loop(client).run(config, "رسالة جديدة", history) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(listOf(previous), history)
    }

    private fun loop(client: OkHttpClient) = AgentLoop(
        toolRegistry = ToolRegistry(emptyList()),
        approvalGate = ApprovalGate({ _, _ -> false }, Dispatchers.Unconfined),
        client = client
    )

    private fun responseClient(body: String) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private companion object {
        val config = AgentLoop.Config(
            baseUrl = "https://api.example.test/v1",
            apiKey = "test-key",
            model = "test-model"
        )
    }
}
