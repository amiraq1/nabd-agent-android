package com.nabd.agent.security

import com.nabd.agent.security.SecureSettings.ReadResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Encryption-at-rest behaviour of [SecureSettings], exercised on a plain JVM through the
 * storage seam so no Android runtime is needed.
 *
 * The guarantees under test: values are bound to their key name (AAD), malformed or truncated
 * payloads fail closed instead of throwing, and losing the Keystore key is recoverable.
 */
class SecureSettingsTest {

    private class InMemoryStore : KeyValueStore {
        val values = mutableMapOf<String, String>()
        override fun read(name: String): String? = values[name]
        override fun write(name: String, value: String): Boolean {
            values[name] = value
            return true
        }

        override fun remove(name: String): Boolean {
            values.remove(name)
            return true
        }

        override fun clear(): Boolean {
            values.clear()
            return true
        }
    }

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun putAndReadRoundTripIncludingEmptyString() {
        val store = InMemoryStore()
        val key = newKey()
        val settings = SecureSettings(store, { key }, {})

        settings.put("provider_api_key", "sk-test-123")
        assertEquals(ReadResult.Found("sk-test-123"), settings.read("provider_api_key"))
        assertEquals("sk-test-123", settings.get("provider_api_key"))

        settings.put("model", "")
        assertEquals("يجب أن تُقبل القيمة الفارغة", ReadResult.Found(""), settings.read("model"))
        assertEquals("", settings.get("model"))

        assertEquals(ReadResult.Missing, settings.read("absent"))
        assertNull(settings.get("absent"))
    }

    @Test
    fun aadBindingPreventsCrossKeySwap() {
        val store = InMemoryStore()
        val key = newKey()
        val settings = SecureSettings(store, { key }, {})
        settings.put("provider_api_key", "sk-secret")

        // An attacker with write access to the store moves the ciphertext to another setting.
        store.values["tavily_api_key"] = store.values.getValue("provider_api_key")

        assertEquals(ReadResult.Corrupted, settings.read("tavily_api_key"))
        assertNull(settings.get("tavily_api_key"))
        assertEquals(
            "القيمة الأصلية يجب أن تبقى سليمة",
            ReadResult.Found("sk-secret"),
            settings.read("provider_api_key")
        )
    }

    @Test
    fun truncatedAndInvalidBase64PayloadsReturnCorrupted() {
        val store = InMemoryStore()
        val settings = SecureSettings(store, { newKey() }, {})

        store.values["thirteen"] = Base64.getEncoder().encodeToString(ByteArray(13))
        store.values["twentySeven"] = Base64.getEncoder().encodeToString(ByteArray(27))
        store.values["invalidBase64"] = "not-valid-base64!!!"
        store.values["empty"] = ""

        listOf("thirteen", "twentySeven", "invalidBase64", "empty").forEach { name ->
            assertEquals("$name يجب أن يُعتبر تالفاً", ReadResult.Corrupted, settings.read(name))
            assertNull(settings.get(name))
        }
    }

    @Test
    fun keyLossOrRotationReturnsCorruptedAndClearAllRecovers() {
        val store = InMemoryStore()
        var key = newKey()
        var keyDeleted = false
        val settings = SecureSettings(store, { key }, { keyDeleted = true; key = newKey() })

        settings.put("provider_api_key", "sk-secret")
        assertEquals(ReadResult.Found("sk-secret"), settings.read("provider_api_key"))

        // Simulates an invalidated/lost Keystore entry: a different key is now handed out.
        key = newKey()
        assertEquals(ReadResult.Corrupted, settings.read("provider_api_key"))
        assertNull(settings.get("provider_api_key"))

        settings.clearAll()
        assertTrue("لم يُحذف مفتاح التخزين", keyDeleted)
        assertEquals(ReadResult.Missing, settings.read("provider_api_key"))
        assertTrue("لم تُمسح القيم", store.values.isEmpty())

        settings.put("provider_api_key", "sk-new")
        assertEquals(ReadResult.Found("sk-new"), settings.read("provider_api_key"))
    }
}
