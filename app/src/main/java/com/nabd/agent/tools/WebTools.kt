package com.nabd.agent.tools

import com.nabd.agent.agent.AgentTool
import com.nabd.agent.net.awaitResponse
import com.nabd.agent.net.readUtf8Bounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Tavily web search. The separate key is supplied only at execution time. */
class TavilySearchTool(
    private val apiKeyProvider: () -> String?,
    private val client: OkHttpClient = defaultClient()
) : AgentTool {
    override val name = "tavily_search"
    override val description = "ابحث في الويب عبر Tavily وأعد نتائج ذات صلة."
    override val parametersSchema: JsonElement = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("properties", buildJsonObject {
            put("query", buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("عبارة البحث"))
            })
        })
        put("required", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("query")) })
        put("additionalProperties", JsonPrimitive(false))
    }

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        val query = (args["query"] as? JsonPrimitive)?.contentOrNull
            ?: return@withContext "وسيط البحث مفقود."
        val apiKey = apiKeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext "لم يُضبط مفتاح Tavily."
        val body = buildJsonObject {
            put("api_key", JsonPrimitive(apiKey))
            put("query", JsonPrimitive(query))
            put("max_results", JsonPrimitive(5))
        }
        val request = Request.Builder()
            .url("https://api.tavily.com/search")
            .post(Json.encodeToString(JsonObject.serializer(), body).toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).awaitResponse().use { response ->
            if (!response.isSuccessful) return@withContext "Tavily أعاد HTTP ${response.code}."
            val responseBody = response.body ?: return@withContext "الاستجابة فارغة."
            responseBody.source()
                .readUtf8Bounded(MAX_TAVILY_RESPONSE_BYTES)
                .text
                .take(MAX_RESULT_CHARS)
                .ifEmpty { "الاستجابة فارغة." }
        }
    }

    companion object {
        private const val MAX_RESULT_CHARS = 50_000
        private const val MAX_TAVILY_RESPONSE_BYTES = 256 * 1024L
        fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Fetches public HTTP(S) pages only. DNS answers are checked and pinned for each request,
 * redirects are revalidated, and response bytes are bounded before decoding.
 */
class FetchUrlTool(
    private val client: OkHttpClient = defaultClient(),
    private val addressGuard: HttpAddressGuard = HttpAddressGuard()
) : AgentTool {
    override val name = "fetch_url"
    override val description = "اجلب نص صفحة HTTP/HTTPS عامة. تُحظر العناوين المحلية والخاصة."
    override val parametersSchema: JsonElement = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("properties", buildJsonObject {
            put("url", buildJsonObject {
                put("type", JsonPrimitive("string"))
                put("description", JsonPrimitive("رابط HTTP/HTTPS عام"))
            })
        })
        put("required", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("url")) })
        put("additionalProperties", JsonPrimitive(false))
    }

    override suspend fun execute(args: JsonObject): String = withContext(Dispatchers.IO) {
        val url = (args["url"] as? JsonPrimitive)?.contentOrNull
            ?: return@withContext "الرابط مفقود."
        var current = try {
            URI(url)
        } catch (_: Exception) {
            return@withContext "الرابط غير صالح."
        }

        for (redirectCount in 0..MAX_REDIRECTS) {
            val resolved = addressGuard.resolvePublicAddresses(current)
                ?: return@withContext "حُظر الرابط: عنوان خاص أو محلي أو غير صالح."
            val host = current.host.removeBrackets()
            val pinnedClient = client.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (!hostname.equals(host, ignoreCase = true)) {
                            throw UnknownHostException("Unexpected host")
                        }
                        return resolved
                    }
                })
                .build()
            val request = try {
                Request.Builder().url(current.toASCIIString()).header("User-Agent", "NabdAgent/1.0").build()
            } catch (_: Exception) {
                return@withContext "الرابط غير صالح."
            }

            var redirectTo: URI? = null
            var pageText: String? = null
            var failure: String? = null
            pinnedClient.newCall(request).awaitResponse().use { response ->
                if (response.isRedirect) {
                    if (redirectCount == MAX_REDIRECTS) {
                        failure = "تجاوز الرابط الحد الأقصى للتحويلات."
                    } else {
                        val location = response.header("Location")
                        if (location == null) {
                            failure = "التحويل لا يحتوي على وجهة."
                        } else {
                            redirectTo = try {
                                current.resolve(location)
                            } catch (_: Exception) {
                                null
                            }
                            if (redirectTo == null) failure = "وجهة التحويل غير صالحة."
                        }
                    }
                } else if (!response.isSuccessful) {
                    failure = "أعاد الموقع HTTP ${response.code}."
                } else {
                    val body = response.body
                    if (body == null) {
                        failure = "استجابة الصفحة فارغة."
                    } else {
                        val bounded = body.source().readUtf8Bounded(MAX_RESPONSE_BYTES.toLong())
                        if (bounded.truncated) {
                            failure = "حُظرت الاستجابة لأنها تتجاوز 1 ميغابايت."
                        } else {
                            pageText = bounded.text.take(MAX_MODEL_CHARS)
                        }
                    }
                }
            }
            if (pageText != null) return@withContext pageText!!
            if (failure != null) return@withContext failure!!
            current = redirectTo ?: return@withContext "وجهة التحويل غير صالحة."
        }
        "تجاوز الرابط الحد الأقصى للتحويلات."
    }

    private fun String.removeBrackets(): String = removePrefix("[").removeSuffix("]")

    companion object {
        private const val MAX_REDIRECTS = 5
        private const val MAX_RESPONSE_BYTES = 1_000_000
        private const val MAX_MODEL_CHARS = 50_000

        fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}

/** DNS validation helper keeps its resolution policy testable. */
class HttpAddressGuard(
    private val resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName
) {
    fun resolvePublicAddresses(uri: URI): List<InetAddress>? {
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null || uri.host.isNullOrBlank()) return null
        if (uri.port !in -1..65535 || uri.port == 0) return null
        val host = uri.host.removePrefix("[").removeSuffix("]")
        return try {
            val answers = resolver(host).distinctBy { it.hostAddress }
            answers.takeIf { it.isNotEmpty() && it.all(::isPublicAddress) }
        } catch (_: Exception) {
            null
        }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false

        val bytes = address.address.map { it.toInt() and 0xff }
        return when (address) {
            is Inet4Address -> isPublicIpv4(bytes)
            is Inet6Address -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(b: List<Int>): Boolean {
        val a = b[0]
        val second = b[1]
        val third = b[2]
        return when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && second in 64..127 -> false // shared / carrier-grade NAT
            a == 169 && second == 254 -> false
            a == 172 && second in 16..31 -> false
            a == 192 && (second == 168 || (second == 0 && third == 0) || (second == 0 && third == 2) || (second == 88 && third == 99)) -> false
            a == 198 && (second in 18..19 || (second == 51 && third == 100)) -> false
            a == 203 && second == 0 && third == 113 -> false
            a >= 224 -> false
            else -> true
        }
    }

    private fun isPublicIpv6(b: List<Int>): Boolean {
        // Only currently allocated global-unicast space is accepted. This excludes ULA,
        // link-local, multicast, transition, documentation and other reserved prefixes.
        if ((b[0] and 0xe0) != 0x20) return false // 2000::/3
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8) return false // docs
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00) return false // Teredo
        if (b[0] == 0x20 && b[1] == 0x02) return false // 6to4
        return true
    }
}
