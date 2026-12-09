package com.nabd.agent.net

import com.nabd.agent.tools.FetchUrlTool
import com.nabd.agent.tools.HttpAddressGuard
import com.nabd.agent.tools.TavilySearchTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Cancellation and read-bound guarantees for the shared OkHttp helpers.
 *
 * The two properties under test:
 *  1. Cancelling the coroutine must abort the in-flight call promptly (no 60s zombie socket).
 *  2. Reading a body must never require the stream to be as large as the limit, and must never
 *     buffer more than the limit in memory.
 */
class OkHttpCancellationAndBoundsTest {

    @Test
    fun awaitResponseCancelsInFlightCallPromptly() = runBlocking {
        val server = ServerSocket(0)
        var acceptedSocket: Socket? = null
        val accepted = CompletableDeferred<Unit>()
        thread(isDaemon = true) {
            runCatching {
                acceptedSocket = server.accept()
                accepted.complete(Unit)
            }
        }

        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
            val call = client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${server.localPort}/never-responds")
                    .build()
            )

            val startedAt = System.nanoTime()
            val job = async { call.awaitResponse().use { "completed" } }
            accepted.await()
            delay(150)
            job.cancel()

            try {
                job.await()
                fail("يجب أن يُلغى النداء ولا يعود بنتيجة")
            } catch (_: CancellationException) {
                // expected
            }

            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("الإلغاء استغرق $elapsedMillis مللي ثانية", elapsedMillis < 1_500)
            assertTrue("لم يُلغَ النداء فعلياً على مستوى OkHttp", call.isCanceled())
        } finally {
            runCatching { acceptedSocket?.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun readUtf8BoundedHandlesShortAndOversizedStreams() {
        val shortStream: BufferedSource = Buffer().writeUtf8("0123456789")
        val shortRead = shortStream.readUtf8Bounded(1_000)
        assertEquals("0123456789", shortRead.text)
        assertFalse("لا يجوز وسم تدفق قصير بأنه مقتطع", shortRead.truncated)

        val oversized = Buffer().write(ByteArray(5 * 1024 * 1024) { 'a'.code.toByte() })
        val boundedRead = oversized.readUtf8Bounded(256 * 1024L)
        assertEquals(256 * 1024, boundedRead.text.length)
        assertTrue("يجب وسم التدفق الكبير بأنه مقتطع", boundedRead.truncated)
        assertTrue(
            "لا يجوز استهلاك كامل التدفق: بقي ${oversized.size} بايت",
            oversized.size > 4_000_000L
        )
    }

    @Test
    fun tavilySearchToolBoundsHugeResponseAndHasCallTimeout() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(fixedBody(ByteArray(5 * 1024 * 1024) { 'x'.code.toByte() }))
                    .build()
            }
            .build()
        val tool = TavilySearchTool(apiKeyProvider = { "test-key" }, client = client)

        val result = tool.execute(buildJsonObject { put("query", JsonPrimitive("نبض")) })

        assertTrue("تجاوز النص الحد: ${result.length}", result.length <= 50_000)
        assertEquals(30_000, TavilySearchTool.defaultClient().callTimeoutMillis)
    }

    @Test
    fun fetchUrlToolHandlesShortResponseWithoutEofException() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html><body>مرحبا بالعالم</body></html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
        val tool = FetchUrlTool(
            client = client,
            addressGuard = HttpAddressGuard { arrayOf(InetAddress.getByName("93.184.216.34")) }
        )

        val result = tool.execute(
            buildJsonObject { put("url", JsonPrimitive("https://example.test/page")) }
        )

        assertTrue("نتيجة غير متوقعة: $result", result.contains("مرحبا بالعالم"))
    }

    @Test
    fun fetchUrlToolRejectsOversizedResponse() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(fixedBody(ByteArray(2 * 1024 * 1024) { 'b'.code.toByte() }))
                    .build()
            }
            .build()
        val tool = FetchUrlTool(
            client = client,
            addressGuard = HttpAddressGuard { arrayOf(InetAddress.getByName("93.184.216.34")) }
        )

        val result = tool.execute(
            buildJsonObject { put("url", JsonPrimitive("https://example.test/huge")) }
        )

        assertTrue("نتيجة غير متوقعة: $result", result.contains("1 ميغابايت"))
    }

    private fun fixedBody(bytes: ByteArray): ResponseBody = object : ResponseBody() {
        override fun contentType() = "text/html".toMediaType()
        override fun contentLength(): Long = bytes.size.toLong()
        override fun source(): BufferedSource = Buffer().write(bytes)
    }
}
