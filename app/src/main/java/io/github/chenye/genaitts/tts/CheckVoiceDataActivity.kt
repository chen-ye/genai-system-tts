package io.github.chenye.genaitts.tts

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import io.github.chenye.genaitts.storage.TtsPreferences

class CheckVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = TtsPreferences.getInstance(applicationContext)
        val voices = VoiceCatalogSnapshotStore.getOrDefault(prefs.resolveDefaultLocale(), prefs)
        @Suppress("DEPRECATION")
        val requested = intent?.getStringArrayListExtra(TextToSpeech.Engine.EXTRA_CHECK_VOICE_DATA_FOR)

        val (availableVoices, unavailableVoices) = VoiceCatalog.partitionCheckVoiceData(
            voices = voices,
            requestedVoiceTags = requested,
        )

        val resultIntent = Intent().apply {
            putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, availableVoices)
            putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, unavailableVoices)
        }
        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, resultIntent)
        finish()
    }
}
