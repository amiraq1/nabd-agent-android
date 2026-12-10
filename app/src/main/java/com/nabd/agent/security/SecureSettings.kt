package com.nabd.agent.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val KEY_ALIAS = "nabd_agent_aes_gcm_v1"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val PREFERENCES_NAME = "nabd_secure_settings"
private const val IV_LENGTH = 12
private const val TAG_BITS = 128

/** IV + GCM tag. A shorter payload cannot be authentic and is rejected before any decryption. */
private const val MIN_PAYLOAD_BYTES = IV_LENGTH + TAG_BITS / 8

/**
 * Storage seam. Keeping SharedPreferences behind this interface lets the encryption path run
 * on a plain JVM, where `android.*` is only a stub.
 */
internal interface KeyValueStore {
    fun read(name: String): String?
    fun write(name: String, value: String): Boolean
    fun remove(name: String): Boolean
    fun clear(): Boolean
}

private class SharedPreferencesStore(context: Context) : KeyValueStore {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    override fun read(name: String): String? = preferences.getString(name, null)

    override fun write(name: String, value: String): Boolean =
        preferences.edit().putString(name, value).commit()

    override fun remove(name: String): Boolean = preferences.edit().remove(name).commit()

    override fun clear(): Boolean = preferences.edit().clear().commit()
}

private object AndroidKeystoreKeys {
    fun getOrCreate(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun delete() {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
    }
}

/** Encrypts every stored setting with an AES-256-GCM key held by Android Keystore. */
class SecureSettings internal constructor(
    private val store: KeyValueStore,
    private val keyProvider: () -> SecretKey,
    private val deleteKey: () -> Unit
) : SecureSettingsStore {
    constructor(context: Context) : this(
        store = SharedPreferencesStore(context),
        keyProvider = AndroidKeystoreKeys::getOrCreate,
        deleteKey = AndroidKeystoreKeys::delete
    )

    sealed interface ReadResult {
        data class Found(val value: String) : ReadResult
        data object Missing : ReadResult
        data object Corrupted : ReadResult
    }

    /**
     * Never throws: a storage or crypto failure is reported as [ReadResult.Corrupted] so the UI
     * can offer a recovery path instead of crashing or failing silently.
     */
    override fun read(name: String): ReadResult {
        val encoded = try {
            store.read(name)
        } catch (_: Exception) {
            return ReadResult.Corrupted
        } ?: return ReadResult.Missing

        val payload = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return ReadResult.Corrupted
        }
        if (payload.size < MIN_PAYLOAD_BYTES) return ReadResult.Corrupted

        return try {
            val iv = payload.copyOfRange(0, IV_LENGTH)
            val ciphertext = payload.copyOfRange(IV_LENGTH, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_BITS, iv))
            // Binds the ciphertext to its setting name: a value cannot be moved between keys.
            cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
            ReadResult.Found(String(cipher.doFinal(ciphertext), Charsets.UTF_8))
        } catch (_: Exception) {
            ReadResult.Corrupted
        }
    }

    /** Backwards-compatible accessor: `null` for both missing and corrupted values. */
    fun get(name: String): String? = (read(name) as? ReadResult.Found)?.value

    override fun put(name: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        check(store.write(name, Base64.getEncoder().encodeToString(payload))) {
            "تعذر حفظ الإعداد المشفر"
        }
    }

    override fun remove(name: String) {
        check(store.remove(name)) { "تعذر حذف الإعداد" }
    }

    /**
     * Recovery path: drop every stored value and the Keystore key, so the next write starts
     * from a fresh, valid key. Never throws — it is the last resort of a broken install.
     */
    override fun clearAll() {
        runCatching { store.clear() }
        runCatching { deleteKey() }
    }
}
