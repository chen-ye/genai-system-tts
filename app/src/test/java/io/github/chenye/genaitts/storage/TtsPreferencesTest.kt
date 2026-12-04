package io.github.chenye.genaitts.storage

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsPreferencesTest {
    @Test
    fun `defaults and updates propagate to StateFlow and persist across instances`() {
        val sharedPrefs = InMemorySharedPreferences()
        val prefs = TtsPreferences(sharedPrefs)

        assertNull(prefs.settings.value.selectedVoiceName)
        assertEquals("en-US", prefs.settings.value.defaultLocaleTag)
        assertFalse(prefs.settings.value.allowVoiceFallback)
        assertTrue(prefs.settings.value.multiSentenceProsodyEnabled)
        assertEquals(Locale.US, prefs.resolveDefaultLocale())

        prefs.setSelectedVoiceName("  star08  ")
        prefs.setDefaultLocaleTag("en-GB")
        prefs.setAllowVoiceFallback(true)
        prefs.setMultiSentenceProsodyEnabled(false)

        assertEquals("star08", prefs.settings.value.selectedVoiceName)
        assertEquals("en-GB", prefs.settings.value.defaultLocaleTag)
        assertTrue(prefs.settings.value.allowVoiceFallback)
        assertFalse(prefs.settings.value.multiSentenceProsodyEnabled)
        assertEquals(Locale.UK, prefs.resolveDefaultLocale())

        // Recreate wrapper over same backing store
        val reloaded = TtsPreferences(sharedPrefs)
        assertEquals("star08", reloaded.getSelectedVoiceName())
        assertEquals("en-GB", reloaded.getDefaultLocaleTag())
        assertTrue(reloaded.isAllowVoiceFallback())
        assertFalse(reloaded.isMultiSentenceProsodyEnabled())

        // Blanking selected voice clears it back to null
        reloaded.setSelectedVoiceName("   ")
        assertNull(reloaded.getSelectedVoiceName())
    }

    @Test
    fun `cached voice catalog persists and reloads across instances`() {
        val sharedPrefs = InMemorySharedPreferences()
        val prefs = TtsPreferences(sharedPrefs)
        assertTrue(prefs.getCachedVoiceCatalog().isEmpty())

        val catalog = listOf(
            io.github.chenye.genaitts.tts.AdvertisedVoice(
                name = "en-us-x-star02",
                locale = Locale.US,
                installed = true,
            ),
            io.github.chenye.genaitts.tts.AdvertisedVoice(
                name = "en-gb-x-star13",
                locale = Locale.UK,
                installed = false,
            ),
        )
        prefs.setCachedVoiceCatalog(catalog)

        val reloaded = TtsPreferences(sharedPrefs)
        assertEquals(catalog, reloaded.getCachedVoiceCatalog())

        reloaded.setCachedVoiceCatalog(emptyList())
        assertTrue(TtsPreferences(sharedPrefs).getCachedVoiceCatalog().isEmpty())
    }

    @Test
    fun `blank locale falls back to en-US`() {
        val prefs = TtsPreferences(InMemorySharedPreferences())
        prefs.setDefaultLocaleTag("  ")
        assertEquals("en-US", prefs.getDefaultLocaleTag())
        assertEquals(Locale.US, prefs.resolveDefaultLocale())
    }
}

internal class InMemorySharedPreferences : SharedPreferences {
    private val store = linkedMapOf<String, Any?>()
    private val listeners = linkedSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = store.toMutableMap()

    override fun getString(key: String?, defValue: String?): String? =
        (store[key] as? String) ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (store[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String?, defValue: Int): Int = (store[key] as? Int) ?: defValue

    override fun getLong(key: String?, defValue: Long): Long = (store[key] as? Long) ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float = (store[key] as? Float) ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        (store[key] as? Boolean) ?: defValue

    override fun contains(key: String?): Boolean = store.containsKey(key)

    override fun edit(): SharedPreferences.Editor = EditorImpl()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners += listener
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners -= listener
    }

    private inner class EditorImpl : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removals = linkedSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = value
            }
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) {
                removals.remove(key)
                pending[key] = values?.toSet()
            }
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) {
                pending.remove(key)
                removals += key
            }
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            val changedKeys = linkedSetOf<String>()
            if (clearAll) {
                changedKeys += store.keys
                store.clear()
            }
            for (k in removals) {
                if (store.containsKey(k)) changedKeys += k
                store.remove(k)
            }
            for ((k, v) in pending) {
                if (v == null) {
                    if (store.containsKey(k)) changedKeys += k
                    store.remove(k)
                } else {
                    store[k] = v
                    changedKeys += k
                }
            }
            for (listener in listeners.toList()) {
                for (k in changedKeys) {
                    listener.onSharedPreferenceChanged(this@InMemorySharedPreferences, k)
                }
            }
        }
    }
}
