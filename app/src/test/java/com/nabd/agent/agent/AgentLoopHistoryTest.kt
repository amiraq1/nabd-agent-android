package com.nabd.agent.agent

import com.nabd.agent.security.ApprovalGate
import kotlinx.coroutines.CancellationException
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

        // Raw IOException no longer escapes: M-08 maps it to a typed, Arabic-only error.
        assertTrue("نوع غير متوقع: $error", error is AgentException)
        assertEquals(AgentError.Network, (error as AgentException).error)
        assertEquals("offline", error.cause?.message)
        assertEquals(listOf(previous), history)
    }

    @Test
    fun invalidJsonResponseRollsBackOnlyCurrentTurn() = runBlocking {
        val previous = JsonObject(mapOf("role" to JsonPrimitive("assistant"), "content" to JsonPrimitive("سابق")))
        val history = mutableListOf(previous)
        val client = responseClient("not-json")

        val error = runCatching { loop(client).run(config, "رسالة جديدة", history) }.exceptionOrNull()

        assertTrue("نوع غير متوقع: $error", error is AgentException)
        assertEquals(AgentError.Protocol, (error as AgentException).error)
        assertEquals(listOf(previous), history)
    }

    @Test
    fun cancellationAfterFirstToolCallRollsBackWholeTurn() = runBlocking {
        val previous = JsonObject(mapOf("role" to JsonPrimitive("assistant"), "content" to JsonPrimitive("سابق")))
        val history = mutableListOf(previous)
        val executedTools = mutableListOf<String>()
        var approvalCount = 0
        val cancellation = CancellationException("cancel during second approval")
        val gate = ApprovalGate(
            onRequestApproval = { _, _ ->
                approvalCount += 1
                if (approvalCount == 1) true else throw cancellation
            },
            mainDispatcher = Dispatchers.Unconfined
        )
        fun recordingTool(toolName: String) = object : AgentTool {
            override val name = toolName
            override val description = "اختبار"
            override val parametersSchema = JsonObject(emptyMap())
            override suspend fun execute(args: JsonObject): String {
                executedTools += name
                return "ok"
            }
        }
        val response = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-first","type":"function","function":{"name":"first_tool","arguments":"{}"}},{"id":"call-second","type":"function","function":{"name":"second_tool","arguments":"{}"}}]}}]}"""
        val agent = AgentLoop(
            toolRegistry = ToolRegistry(listOf(recordingTool("first_tool"), recordingTool("second_tool"))),
            approvalGate = gate,
            client = responseClient(response)
        )

        val error = runCatching { agent.run(config, "رسالة جديدة", history) }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertEquals(2, approvalCount)
        assertEquals(listOf("first_tool"), executedTools)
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
