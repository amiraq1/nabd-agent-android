package com.nabd.agent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Outbound policy of [FetchUrlTool]: scheme, port, and content type are decided before any
 * byte reaches the model.
 *
 * The threat is a page that talks the model into fetching `https://victim.tld:6379/` or an
 * `image/png` blob and feeding the raw bytes into the context.
 */
class FetchUrlPolicyTest {

    @Test
    fun cleartextHttpUrlIsRejectedEarlyWithArabicMessage() = runBlocking {
        val requests = AtomicInteger()
        val tool = tool(requests) { CountingBody("text/plain".toMediaType(), "ok".toByteArray()) }

        val result = tool.execute(url("http://example.com/"))

        assertTrue("رسالة غير واضحة: $result", result.contains("HTTPS"))
        assertEquals("لم يكن يجب لمس الشبكة إطلاقاً", 0, requests.get())
    }

    @Test
    fun nonWebPortsAreRejectedAndAllowedHttpsPortsPass() = runBlocking {
        val requests = AtomicInteger()
        val tool = tool(requests) { CountingBody("text/plain".toMediaType(), "ok".toByteArray()) }

        listOf(
            "https://example.com:22/",
            "https://example.com:6379/",
            "https://example.com:8080/",
            "https://example.com:80/"
        ).forEach { candidate ->
            assertFalse("$candidate كان يجب أن يُرفض", tool.execute(url(candidate)) == "ok")
        }
        assertEquals("رُفضت المنافذ لكن بعد لمس الشبكة", 0, requests.get())

        listOf(
            "https://example.com/",
            "https://example.com:443/",
            "https://example.com:8443/"
        ).forEach { candidate ->
            assertEquals("$candidate كان يجب أن يمر", "ok", tool.execute(url(candidate)))
        }
        assertEquals(3, requests.get())
    }

    @Test
    fun binaryAndMissingContentTypesAreRejectedWithoutReadingBody() = runBlocking {
        val candidates = listOf(
            "image/png".toMediaType(),
            "application/pdf".toMediaType(),
            "application/octet-stream".toMediaType(),
            null
        )

        candidates.forEach { mediaType ->
            val body = CountingBody(mediaType, ByteArray(64) { 0x41 })
            val result = tool(AtomicInteger()) { body }.execute(url("https://example.com/file"))

            assertTrue("رسالة غير واضحة ($mediaType): $result", result.contains("نوع المحتوى غير مدعوم"))
            assertEquals("قُرئ الجسم رغم رفض النوع ($mediaType)", 0L, body.bytesRead.get())
        }
    }

    @Test
    fun htmlContentIsStrippedOfScriptsStylesAndTags() = runBlocking {
        val html = "<html><head><style>body{}</style></head><body>" +
            "<!-- تعليق --><script>alert(1)</script><p>مرحباً &amp; أهلاً</p></body></html>"
        val tool = tool(AtomicInteger()) {
            CountingBody("text/html; charset=utf-8".toMediaType(), html.toByteArray())
        }

        val result = tool.execute(url("https://example.com/page"))

        assertTrue("النص لم يُستخرج: $result", result.contains("مرحباً & أهلاً"))
        assertFalse("بقي سكربت: $result", result.contains("alert(1)"))
        assertFalse("بقيت أنماط: $result", result.contains("body{}"))
        assertFalse("بقي تعليق: $result", result.contains("تعليق"))
        assertFalse("بقيت وسوم: $result", result.contains("<p>"))
    }

    @Test
    fun plainTextAndJsonAreNotHtmlStripped() = runBlocking {
        val json = """{"expr":"a < b && c > d"}"""
        val jsonResult = tool(AtomicInteger()) {
            CountingBody("application/json".toMediaType(), json.toByteArray())
        }.execute(url("https://example.com/data"))
        assertEquals("شُوِّه JSON", json, jsonResult)

        val plain = "a < b && c > d"
        val plainResult = tool(AtomicInteger()) {
            CountingBody("text/plain".toMediaType(), plain.toByteArray())
        }.execute(url("https://example.com/plain"))
        assertEquals("شُوِّه النص العادي", plain, plainResult)
    }

    @Test
    fun xmlSubtypesWithSuffixAreAccepted() = runBlocking {
        val payload = "<rss><title>نبض</title></rss>"
        val result = tool(AtomicInteger()) {
            CountingBody("application/rss+xml".toMediaType(), payload.toByteArray())
        }.execute(url("https://example.com/feed"))

        assertTrue("لم يُقرأ XML: $result", result.contains("نبض"))
    }

    // ---------- helpers ----------

    private fun tool(requests: AtomicInteger, bodyFactory: () -> ResponseBody): FetchUrlTool {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requests.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyFactory())
                    .build()
            }
            .build()
        return FetchUrlTool(
            client = client,
            addressGuard = HttpAddressGuard { arrayOf(InetAddress.getByName("93.184.216.34")) }
        )
    }

    private fun url(value: String): JsonObject = buildJsonObject { put("url", JsonPrimitive(value)) }

    /** Counts bytes actually pulled from the stream, so "did not read" is observable. */
    private class CountingBody(
        private val mediaType: MediaType?,
        private val bytes: ByteArray
    ) : ResponseBody() {
        val bytesRead = AtomicLong()

        private val source: BufferedSource by lazy {
            object : ForwardingSource(Buffer().write(bytes)) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val read = super.read(sink, byteCount)
                    if (read > 0) bytesRead.addAndGet(read)
                    return read
                }
            }.buffer()
        }

        override fun contentType(): MediaType? = mediaType
        override fun contentLength(): Long = bytes.size.toLong()
        override fun source(): BufferedSource = source
    }
}
