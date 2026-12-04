package io.github.chenye.genaitts.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.chenye.genaitts.tts.AdvertisedVoice
import io.github.chenye.genaitts.tts.VoiceCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class TtsSettingsSnapshot(
    val selectedVoiceName: String? = null,
    val defaultLocaleTag: String = TtsPreferences.DEFAULT_LOCALE_TAG,
    val allowVoiceFallback: Boolean = false,
    val multiSentenceProsodyEnabled: Boolean = true,
) {
    fun resolveDefaultLocale(): Locale {
        val parsed = Locale.forLanguageTag(defaultLocaleTag)
        return if (parsed.language.isNullOrBlank() || parsed.language == "und") {
            Locale.US
        } else {
            parsed
        }
    }
}

class TtsPreferences(
    private val prefs: SharedPreferences,
) {
    private val _settings = MutableStateFlow(readSnapshot())
    val settings: StateFlow<TtsSettingsSnapshot> = _settings.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key != KEY_CACHED_VOICE_CATALOG) {
            _settings.value = readSnapshot()
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun getSelectedVoiceName(): String? = _settings.value.selectedVoiceName

    fun setSelectedVoiceName(voiceName: String?) {
        val cleaned = voiceName?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit {
            if (cleaned == null) remove(KEY_SELECTED_VOICE) else putString(KEY_SELECTED_VOICE, cleaned)
        }
        _settings.value = readSnapshot()
    }

    fun getDefaultLocaleTag(): String = _settings.value.defaultLocaleTag

    fun setDefaultLocaleTag(localeTag: String) {
        val cleaned = localeTag.trim().ifEmpty { DEFAULT_LOCALE_TAG }
        prefs.edit { putString(KEY_DEFAULT_LOCALE_TAG, cleaned) }
        _settings.value = readSnapshot()
    }

    fun isAllowVoiceFallback(): Boolean = _settings.value.allowVoiceFallback

    fun setAllowVoiceFallback(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_ALLOW_VOICE_FALLBACK, enabled) }
        _settings.value = readSnapshot()
    }

    fun isMultiSentenceProsodyEnabled(): Boolean = _settings.value.multiSentenceProsodyEnabled

    fun setMultiSentenceProsodyEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_MULTI_SENTENCE_PROSODY, enabled) }
        _settings.value = readSnapshot()
    }

    fun resolveDefaultLocale(): Locale = _settings.value.resolveDefaultLocale()

    fun getCachedVoiceCatalog(): List<AdvertisedVoice> =
        VoiceCatalog.deserializeVoices(prefs.getString(KEY_CACHED_VOICE_CATALOG, null))

    fun setCachedVoiceCatalog(voices: List<AdvertisedVoice>) {
        val serialized = VoiceCatalog.serializeVoices(voices)
        prefs.edit {
            if (serialized.isEmpty()) {
                remove(KEY_CACHED_VOICE_CATALOG)
            } else {
                putString(KEY_CACHED_VOICE_CATALOG, serialized)
            }
        }
    }

    private fun readSnapshot(): TtsSettingsSnapshot {
        val voice = prefs.getString(KEY_SELECTED_VOICE, null)?.trim()?.takeIf { it.isNotEmpty() }
        val localeTag = prefs.getString(KEY_DEFAULT_LOCALE_TAG, DEFAULT_LOCALE_TAG)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_LOCALE_TAG
        val fallback = prefs.getBoolean(KEY_ALLOW_VOICE_FALLBACK, false)
        val multiSentenceProsody = prefs.getBoolean(KEY_MULTI_SENTENCE_PROSODY, true)
        return TtsSettingsSnapshot(
            selectedVoiceName = voice,
            defaultLocaleTag = localeTag,
            allowVoiceFallback = fallback,
            multiSentenceProsodyEnabled = multiSentenceProsody,
        )
    }

    companion object {
        private const val PREFS_NAME = "genai_system_tts_prefs"
        private const val KEY_SELECTED_VOICE = "selected_voice_name"
        private const val KEY_DEFAULT_LOCALE_TAG = "default_locale_tag"
        private const val KEY_ALLOW_VOICE_FALLBACK = "allow_voice_fallback"
        private const val KEY_MULTI_SENTENCE_PROSODY = "multi_sentence_prosody_enabled"
        private const val KEY_CACHED_VOICE_CATALOG = "cached_voice_catalog_v1"
        const val DEFAULT_LOCALE_TAG = "en-US"

        @Volatile
        private var instance: TtsPreferences? = null

        fun getInstance(context: Context): TtsPreferences {
            return instance ?: synchronized(this) {
                instance ?: TtsPreferences(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { instance = it }
            }
        }
    }
}
