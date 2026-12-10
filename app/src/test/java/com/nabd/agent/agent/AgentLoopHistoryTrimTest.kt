package com.nabd.agent.agent

import com.nabd.agent.security.ApprovalGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Context-window guarantees for [AgentLoop].
 *
 * Two invariants:
 *  1. A single tool result cannot blow up the context: it is capped before being stored.
 *  2. Trimming never splits an `assistant` tool-call message from its `tool` replies, and it
 *     never drops the user message of the turn that is currently running.
 */
class AgentLoopHistoryTrimTest {

    @Test
    fun oversizedToolResultIsTruncatedBeforeStoringInHistory() = runBlocking {
        val huge = "x".repeat(50_000)
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(RecordingTool("fetch_url") { huge })),
            approvalGate = ApprovalGate({ _, _ -> true }, Dispatchers.Unconfined, timeoutMillis = 60_000),
            client = scriptedClient(listOf(toolCallResponse("fetch_url"), textResponse("تم"))),
            maxStoredToolResultChars = 100
        )
        val history = mutableListOf<JsonObject>()

        val result = loop.run(config, "اجلب الصفحة", history)

        assertEquals("تم", result)
        val toolMessage = history.first { roleOf(it) == "tool" }
        val content = contentOf(toolMessage)
        // The fence now carries a per-run nonce (M-02), so match it with an optional suffix.
        val opener = Regex("<<<UNTRUSTED_EXTERNAL_DATA(?::[0-9a-f]+)?>>>")
        val closer = Regex("<<<END_UNTRUSTED_EXTERNAL_DATA(?::[0-9a-f]+)?>>>")
        val openerMatch = opener.find(content)
        val closerMatch = closer.find(content)
        assertTrue("فُقدت علامة البداية", openerMatch != null)
        assertTrue("فُقدت علامة النهاية", closerMatch != null)
        assertTrue("لا توجد لاحقة اقتطاع عربية", content.contains("تم اقتطاع"))
        val payload = content
            .substringAfter(openerMatch!!.value)
            .substringBefore(closerMatch!!.value)
            .trim()
        assertTrue("لم يُقتطع المحتوى: ${payload.length}", payload.length <= 160)
        assertTrue("اقتُطع أكثر من اللازم: ${payload.length}", payload.length >= 100)
    }

    @Test
    fun historyIsTrimmedBeforeEachRequestKeepingToolCallPairingIntact() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<List<JsonObject>>())
        val callCount = AtomicInteger()
        val client = requestRecordingClient(requests, callCount) { index ->
            if (index % 2 == 1) toolCallResponse("fetch_url") else textResponse("تم")
        }
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(RecordingTool("fetch_url") { "y".repeat(900) })),
            approvalGate = ApprovalGate({ _, _ -> true }, Dispatchers.Unconfined, timeoutMillis = 60_000),
            client = client,
            maxHistoryChars = 4_000,
            maxStoredToolResultChars = 1_000
        )
        val history = mutableListOf<JsonObject>()

        repeat(5) { index -> loop.run(config, "مهمة $index", history) }

        assertTrue("لم تُسجَّل أي طلبات", requests.isNotEmpty())
        requests.forEachIndexed { index, messages ->
            val historyMessages = messages.drop(1) // first element is the system prompt
            val total = historyMessages.sumOf { it.toString().length }
            assertTrue("الطلب $index تجاوز الحد: $total حرفاً", total <= 4_000)
            assertNoOrphanToolCalls(historyMessages)
            assertNoToolWithoutPrecedingCall(historyMessages)
            val lastUser = historyMessages.lastOrNull { roleOf(it) == "user" }
            assertNotNull("الطلب $index بلا رسالة user", lastUser)
        }
    }

    @Test
    fun singleLongTurnWithMultipleToolStepsTrimsOldestToolGroupWithoutDroppingUserMessage() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<List<JsonObject>>())
        val callCount = AtomicInteger()
        val client = requestRecordingClient(requests, callCount) { toolCallResponse("fetch_url") }
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(RecordingTool("fetch_url") { "z".repeat(900) })),
            approvalGate = ApprovalGate({ _, _ -> true }, Dispatchers.Unconfined, timeoutMillis = 60_000),
            client = client,
            maxHistoryChars = 3_000,
            maxStoredToolResultChars = 1_000
        )
        val history = mutableListOf<JsonObject>()

        loop.run(config, "مهمة طويلة", history)

        assertEquals("حُذفت رسالة المستخدم", "user", roleOf(history[0]))
        assertEquals("مهمة طويلة", contentOf(history[0]))
        val survivingBlocks = history.count { roleOf(it) == "assistant" && it["tool_calls"] != null }
        assertTrue("لم تُحذف أي مجموعة أدوات: $survivingBlocks", survivingBlocks < 8)
        assertNoOrphanToolCalls(history)
        assertNoToolWithoutPrecedingCall(history)
        val lastRequest = requests.last().drop(1)
        assertTrue(
            "الطلب الأخير تجاوز الحد: ${lastRequest.sumOf { it.toString().length }}",
            lastRequest.sumOf { it.toString().length } <= 3_000
        )
    }

    @Test
    fun rollbackAfterTrimmingPreviousTurnsDoesNotCorruptHistoryOrThrow() = runBlocking {
        val history = mutableListOf<JsonObject>()
        repeat(3) { index ->
            history += message("user", "قديم $index")
            history += message("assistant", "رد $index ".repeat(500))
        }
        val callCount = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (callCount.incrementAndGet() == 1) {
                    jsonResponse(chain.request(), toolCallResponse("fetch_url"))
                } else {
                    throw IOException("offline")
                }
            }
            .build()
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(RecordingTool("fetch_url") { "w".repeat(700) })),
            approvalGate = ApprovalGate({ _, _ -> true }, Dispatchers.Unconfined, timeoutMillis = 60_000),
            client = client,
            maxHistoryChars = 8_000,
            maxStoredToolResultChars = 800
        )

        val error = runCatching { loop.run(config, "المهمة الجديدة", history) }.exceptionOrNull()

        assertTrue("استثناء غير متوقع: $error", error is AgentException)
        assertEquals(AgentError.Network, (error as AgentException).error)
        assertTrue(
            "بقي أثر من الدور الفاشل: ${history.map(::roleOf)}",
            history.none { contentOf(it).contains("المهمة الجديدة") }
        )
        assertTrue("لم يبقَ شيء من التاريخ القديم", history.isNotEmpty())
        assertEquals("التاريخ القديم غير سليم: ${history.map(::roleOf)}", 4, history.size)
        assertEquals(2, history.count { roleOf(it) == "user" })
        assertNoOrphanToolCalls(history)
        assertNoToolWithoutPrecedingCall(history)
    }

    // ---------- helpers ----------

    private class RecordingTool(
        override val name: String,
        private val result: () -> String
    ) : AgentTool {
        override val description: String = "اختبار"
        override val parametersSchema = JsonObject(emptyMap())

        override suspend fun execute(args: JsonObject): String = result()
    }

    private fun requestRecordingClient(
        requests: MutableList<List<JsonObject>>,
        callCount: AtomicInteger,
        responder: (Int) -> String
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body?.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            requests += body.getValue("messages").jsonArray.map { it.jsonObject }
            jsonResponse(chain.request(), responder(callCount.incrementAndGet()))
        }
        .build()

    private fun scriptedClient(responses: List<String>): OkHttpClient {
        val index = AtomicInteger()
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = responses.getOrNull(index.getAndIncrement())
                    ?: error("No mocked response remains")
                jsonResponse(chain.request(), body)
            }
            .build()
    }

    private fun jsonResponse(request: okhttp3.Request, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun toolCallResponse(name: String): String = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("message", buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonNull)
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", JsonPrimitive("call-0"))
                            put("type", JsonPrimitive("function"))
                            put("function", buildJsonObject {
                                put("name", JsonPrimitive(name))
                                put("arguments", JsonPrimitive("""{"url":"https://example.test"}"""))
                            })
                        })
                    })
                })
            })
        })
    }.toString()

    private fun textResponse(text: String): String = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("message", buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonPrimitive(text))
                })
            })
        })
    }.toString()

    private fun message(role: String, content: String): JsonObject = buildJsonObject {
        put("role", JsonPrimitive(role))
        put("content", JsonPrimitive(content))
    }

    private fun roleOf(message: JsonObject): String? =
        (message["role"] as? JsonPrimitive)?.contentOrNull

    private fun contentOf(message: JsonObject): String =
        (message["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun assertNoOrphanToolCalls(history: List<JsonObject>) {
        history.forEachIndexed { index, message ->
            if (roleOf(message) != "assistant") return@forEachIndexed
            val calls = message["tool_calls"] as? JsonArray ?: return@forEachIndexed
            val announced = calls.mapNotNull { element ->
                (element as? JsonObject)?.get("id").let { (it as? JsonPrimitive)?.contentOrNull }
            }.toSet()
            val answered = history.drop(index + 1).mapNotNull { later ->
                (later["tool_call_id"] as? JsonPrimitive)?.contentOrNull
            }.toSet()
            assertEquals(
                "الرسالة $index تعلن tool_calls بلا ردود مطابقة: ${announced - answered}",
                emptySet<String>(),
                announced - answered
            )
        }
    }

    private fun assertNoToolWithoutPrecedingCall(messages: List<JsonObject>) {
        val announced = mutableSetOf<String>()
        messages.forEachIndexed { index, message ->
            when (roleOf(message)) {
                "assistant" -> (message["tool_calls"] as? JsonArray)?.forEach { element ->
                    ((element as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                        ?.let(announced::add)
                }

                "tool" -> {
                    val id = (message["tool_call_id"] as? JsonPrimitive)?.contentOrNull
                    assertTrue(
                        "رسالة tool في $index بلا assistant سابق يعلن id=$id",
                        id != null && id in announced
                    )
                }
            }
        }
    }

    private companion object {
        val config = AgentLoop.Config(
            baseUrl = "https://api.example.test/v1",
            apiKey = "test-key",
            model = "test-model"
        )
    }
}
