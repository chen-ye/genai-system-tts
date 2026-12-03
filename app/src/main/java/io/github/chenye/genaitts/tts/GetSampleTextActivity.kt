package io.github.chenye.genaitts.tts

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech

class GetSampleTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val language = intent?.getStringExtra("language")
        val sampleText = VoiceCatalog.sampleTextForLanguage(language)

        if (sampleText != null) {
            val resultIntent = Intent().apply {
                putExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT, sampleText)
            }
            setResult(TextToSpeech.LANG_AVAILABLE, resultIntent)
        } else {
            setResult(TextToSpeech.LANG_NOT_SUPPORTED)
        }
        finish()
    }
}
