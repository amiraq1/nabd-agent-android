package com.nabd.agent.agent

import com.nabd.agent.security.ApprovalGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Budget and termination guarantees for [AgentLoop].
 *
 * The governing invariant: a turn must always terminate, and the history it leaves behind
 * must stay protocol-valid (no `assistant` message whose `tool_calls` lack matching `tool`
 * replies), otherwise the provider rejects the next turn with HTTP 400.
 */
class AgentLoopBudgetTest {

    @Test
    fun modelAlwaysAsksForToolStopsAtConsecutiveRejections() = runBlocking {
        val modelCalls = AtomicInteger()
        val executed = AtomicInteger()
        val tool = RecordingTool("fetch_url") { executed.incrementAndGet(); "ok" }
        val gate = ApprovalGate(
            onRequestApproval = { _, _ -> false },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 60_000
        )
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(tool)),
            approvalGate = gate,
            client = alwaysToolCallClient(modelCalls)
        )
        val history = mutableListOf<JsonObject>()

        val result = loop.run(config, "ابدأ", history)

        assertEquals("توقف التنفيذ: رُفضت الأدوات 3 مرات متتالية.", result)
        assertTrue(
            "عدد نداءات النموذج يجب ألا يتجاوز 3 لكنه ${modelCalls.get()}",
            modelCalls.get() <= 3
        )
        assertEquals("لا يجوز تنفيذ أي أداة مرفوضة", 0, executed.get())
        assertNoOrphanToolCalls(history)
    }

    @Test
    fun modelStopsAtMaxStepsWhenAlwaysApproved() = runBlocking {
        val modelCalls = AtomicInteger()
        val tool = RecordingTool("fetch_url") { "ok" }
        val gate = ApprovalGate(
            onRequestApproval = { _, _ -> true },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 60_000
        )
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(tool)),
            approvalGate = gate,
            client = alwaysToolCallClient(modelCalls)
        )
        val history = mutableListOf<JsonObject>()

        val result = loop.run(config, "ابدأ", history)

        assertEquals("توقف التنفيذ: تجاوز الحد الأقصى للخطوات (8).", result)
        assertEquals("يجب أن يتوقف بعد maxSteps نداءً بالضبط", 8, modelCalls.get())
        assertNoOrphanToolCalls(history)
    }

    @Test
    fun modelStopsAtMaxToolCallsPerTurn() = runBlocking {
        val modelCalls = AtomicInteger()
        val executed = AtomicInteger()
        val tool = RecordingTool("fetch_url") { executed.incrementAndGet(); "ok" }
        val gate = ApprovalGate(
            onRequestApproval = { _, _ -> true },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 60_000
        )
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(tool)),
            approvalGate = gate,
            client = manyToolCallsClient(13, modelCalls)
        )
        val history = mutableListOf<JsonObject>()

        val result = loop.run(config, "ابدأ", history)

        assertEquals("توقف التنفيذ: تجاوز الحد الأقصى لاستدعاءات الأدوات (12).", result)
        assertEquals("يجب ألا تُنفّذ أدوات زائدة عن الحد", 12, executed.get())
        assertEquals("استجابة واحدة تكفي لإحداث التوقف", 1, modelCalls.get())
        assertNoOrphanToolCalls(history)
    }

    @Test
    fun turnTimeoutReturnsArabicMessageWithoutSwallowingUserCancel() = runBlocking {
        val gate = ApprovalGate(
            onRequestApproval = { _, _ -> awaitCancellation() },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 60_000
        )
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(RecordingTool("fetch_url") { "ok" })),
            approvalGate = gate,
            client = alwaysToolCallClient(AtomicInteger()),
            maxTurnMillis = 50
        )

        val result = loop.run(config, "ابدأ", mutableListOf())

        assertEquals("توقف التنفيذ: انتهت المهلة القصوى للدور.", result)
    }

    @Test
    fun userCancellationStillPropagatesAsCancellation() = runBlocking {
        val reachedGate = CompletableDeferred<Unit>()
        val gate = ApprovalGate(
            onRequestApproval = { _, _ ->
                reachedGate.complete(Unit)
                awaitCancellation()
            },
            mainDispatcher = Dispatchers.Unconfined,
            timeoutMillis = 60_000
        )
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(listOf(RecordingTool("fetch_url") { "ok" })),
            approvalGate = gate,
            client = alwaysToolCallClient(AtomicInteger()),
            maxTurnMillis = 60_000
        )
        val job = async { loop.run(config, "ابدأ", mutableListOf()) }
        reachedGate.await()
        job.cancel(CancellationException("user cancelled"))

        try {
            job.await()
            fail("يجب أن يُعاد رمي CancellationException الخاصة بالمستخدم")
        } catch (actual: CancellationException) {
            assertEquals("user cancelled", actual.message)
        }
    }

    @Test
    fun requestIncludesMaxTokens() = runBlocking {
        val capturedBody = AtomicReference<String>("")
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val buffer = Buffer()
                chain.request().body?.writeTo(buffer)
                capturedBody.set(buffer.readUtf8())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(textResponse("تم").toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val loop = AgentLoop(
            toolRegistry = ToolRegistry(emptyList()),
            approvalGate = ApprovalGate({ _, _ -> false }, Dispatchers.Unconfined),
            client = client
        )

        val result = loop.run(config, "مرحباً", mutableListOf())

        assertEquals("تم", result)
        assertTrue(
            "جسم الطلب لا يحتوي max_tokens: ${capturedBody.get()}",
            capturedBody.get().contains("\"max_tokens\":2048")
        )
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

    private fun alwaysToolCallClient(modelCalls: AtomicInteger): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                modelCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(singleToolCallResponse().toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    private fun manyToolCallsClient(count: Int, modelCalls: AtomicInteger): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                modelCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        toolCallResponse(List(count) { "fetch_url" to """{"url":"https://example.test"}""" })
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()

    private fun singleToolCallResponse(): String =
        toolCallResponse(listOf("fetch_url" to """{"url":"https://example.test"}"""))

    private fun toolCallResponse(calls: List<Pair<String, String>>): String = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("message", buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonNull)
                    put("tool_calls", buildJsonArray {
                        calls.forEachIndexed { index, (name, arguments) ->
                            add(buildJsonObject {
                                put("id", JsonPrimitive("call-$index"))
                                put("type", JsonPrimitive("function"))
                                put("function", buildJsonObject {
                                    put("name", JsonPrimitive(name))
                                    put("arguments", JsonPrimitive(arguments))
                                })
                            })
                        }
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

    /**
     * Every `tool_call_id` announced by an `assistant` message must be answered by a `tool`
     * message that follows it. Anything else is an orphan and makes the next request invalid.
     */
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

    private fun roleOf(message: JsonObject): String? =
        (message["role"] as? JsonPrimitive)?.contentOrNull

    private companion object {
        val config = AgentLoop.Config(
            baseUrl = "https://api.example.test/v1",
            apiKey = "test-key",
            model = "test-model"
        )
    }
}
