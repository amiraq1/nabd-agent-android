package com.nabd.agent.security

/**
 * Test seam for [SecureSettings].
 *
 * [SecureSettings] itself has an `internal` constructor that needs a real `Context` for its
 * production path, so a ViewModel cannot be exercised on a plain JVM through it. This interface
 * names only the behaviour the UI layer uses, letting a fake stand in without Robolectric while
 * the production class stays the single implementation of the crypto.
 */
interface SecureSettingsStore {
    fun read(name: String): SecureSettings.ReadResult
    fun put(name: String, value: String)
    fun remove(name: String)
    fun clearAll()
}
