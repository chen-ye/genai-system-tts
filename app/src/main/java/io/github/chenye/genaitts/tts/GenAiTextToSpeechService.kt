package io.github.chenye.genaitts.tts

import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import io.github.chenye.genaitts.storage.TtsPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

object VoiceCatalogSnapshotStore {
    private val latestVoices = AtomicReference<List<AdvertisedVoice>>(emptyList())

    fun update(voices: List<AdvertisedVoice>) {
        if (voices.isNotEmpty()) {
            latestVoices.set(voices)
        }
    }

    fun getOrDefault(defaultLocale: Locale): List<AdvertisedVoice> {
        val current = latestVoices.get()
        if (current.isNotEmpty()) return current
        return VoiceCatalog.buildAdvertisedVoices(
            mlKitVoices = emptyList(),
            googleCandidates = emptyList(),
            defaultLocale = defaultLocale,
        )
    }
}

class GenAiTextToSpeechService : TextToSpeechService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var preferences: TtsPreferences
    private lateinit var mlKitRepository: MlKitVoiceRepository
    private lateinit var pcmBridge: GoogleTtsPcmBridge

    private val mlKitVoicesRef = AtomicReference<List<GenAiVoiceDescriptor>>(emptyList())
    private val googleVoicesRef = AtomicReference<List<GoogleVoiceCandidate>>(emptyList())
    private val catalogLocaleRef = AtomicReference<Locale?>(null)
    private val activeLocaleRef = AtomicReference(Locale.US)
    private val activeVoiceNameRef = AtomicReference<String?>(null)

    override fun onCreate() {
        // TextToSpeechService.onCreate() invokes onLoadLanguage() synchronously,
        // so dependencies read by onLoadLanguage() must be initialized before super.onCreate().
        preferences = TtsPreferences.getInstance(applicationContext)
        mlKitRepository = MlKitVoiceRepository(applicationContext)
        pcmBridge = GoogleTtsPcmBridge(applicationContext)

        val defaultLocale = preferences.resolveDefaultLocale()
        activeLocaleRef.set(defaultLocale)
        activeVoiceNameRef.set(preferences.getSelectedVoiceName())

        super.onCreate()

        serviceScope.launch {
            refreshCatalog(defaultLocale)
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        pcmBridge.shutdown()
        mlKitRepository.close()
        super.onDestroy()
    }

    private suspend fun refreshCatalog(preferredLocale: Locale) {
        catalogLocaleRef.set(preferredLocale)
        val discovery = runCatching { mlKitRepository.discoverVoices(preferredLocale) }.getOrNull()
        if (discovery != null && discovery.voices.isNotEmpty()) {
            mlKitVoicesRef.set(discovery.voices)
        }
        val googleCandidates = runCatching { pcmBridge.queryGoogleVoices() }.getOrDefault(emptyList())
        if (googleCandidates.isNotEmpty()) {
            googleVoicesRef.set(googleCandidates)
        }
        val mlKitVoices = mlKitVoicesRef.get()
        if (mlKitVoices.isNotEmpty() || googleVoicesRef.get().isNotEmpty()) {
            val voices = VoiceCatalog.buildAdvertisedVoices(
                mlKitVoices = mlKitVoices,
                googleCandidates = googleVoicesRef.get(),
                defaultLocale = preferredLocale,
            )
            VoiceCatalogSnapshotStore.update(voices)
        }
    }

    private fun currentAdvertisedVoices(): List<AdvertisedVoice> {
        val defaultLocale = preferences.resolveDefaultLocale()
        val lastCatalogLocale = catalogLocaleRef.get()
        if (lastCatalogLocale != null && lastCatalogLocale != defaultLocale) {
            catalogLocaleRef.set(defaultLocale)
            serviceScope.launch {
                refreshCatalog(defaultLocale)
            }
        }
        val mlKitVoices = mlKitVoicesRef.get()
        val googleCandidates = googleVoicesRef.get()
        if (mlKitVoices.isEmpty() && googleCandidates.isEmpty()) {
            return VoiceCatalogSnapshotStore.getOrDefault(defaultLocale)
        }
        val voices = VoiceCatalog.buildAdvertisedVoices(
            mlKitVoices = mlKitVoices,
            googleCandidates = googleCandidates,
            defaultLocale = defaultLocale,
        )
        VoiceCatalogSnapshotStore.update(voices)
        return voices
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        return VoiceCatalog.resolveLanguageAvailability(
            voices = currentAdvertisedVoices(),
            lang = lang,
            country = country,
            variant = variant,
        )
    }

    override fun onGetLanguage(): Array<String> {
        val locale = activeLocaleRef.get() ?: Locale.US
        val isoLang = runCatching { locale.isO3Language }.getOrDefault("eng").ifBlank { "eng" }
        val isoCountry = runCatching { locale.isO3Country }.getOrDefault("").ifBlank { "" }
        val variant = if (isoCountry.isEmpty()) "" else locale.variant.orEmpty()
        return arrayOf(isoLang, isoCountry, variant)
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        val voices = currentAdvertisedVoices()
        val availability = VoiceCatalog.resolveLanguageAvailability(voices, lang, country, variant)
        if (availability >= TextToSpeech.LANG_AVAILABLE) {
            val resolved = VoiceCatalog.resolveLocale(
                voices = voices,
                lang = lang,
                country = country,
                variant = variant,
                fallback = preferences.resolveDefaultLocale(),
            )
            activeLocaleRef.set(resolved)
        }
        return availability
    }

    override fun onGetVoices(): List<Voice> {
        return currentAdvertisedVoices().map { it.toAndroidVoice() }
    }

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? {
        val voices = currentAdvertisedVoices()
        return VoiceCatalog.selectDefaultVoiceName(
            voices = voices,
            lang = lang,
            country = country,
            variant = variant,
            preferredVoiceName = preferences.getSelectedVoiceName() ?: activeVoiceNameRef.get(),
        )
    }

    override fun onIsValidVoiceName(voiceName: String?): Int {
        val clean = voiceName?.trim().orEmpty()
        if (clean.isEmpty()) return TextToSpeech.ERROR
        val found = currentAdvertisedVoices().any { it.name.equals(clean, ignoreCase = true) }
        return if (found) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    }

    override fun onLoadVoice(voiceName: String?): Int {
        val clean = voiceName?.trim().orEmpty()
        if (clean.isEmpty()) return TextToSpeech.ERROR
        val matched = currentAdvertisedVoices().firstOrNull { it.name.equals(clean, ignoreCase = true) }
            ?: return TextToSpeech.ERROR
        activeVoiceNameRef.set(matched.name)
        activeLocaleRef.set(matched.locale)
        return TextToSpeech.SUCCESS
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val settings = preferences.settings.value
        val voices = currentAdvertisedVoices()

        val requestedVoice = request.voiceName?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedVoiceName = requestedVoice
            ?: settings.selectedVoiceName
            ?: activeVoiceNameRef.get()
            ?: VoiceCatalog.selectDefaultVoiceName(
                voices = voices,
                lang = request.language,
                country = request.country,
                variant = request.variant,
                preferredVoiceName = settings.selectedVoiceName,
            )

        val resolvedLocale = VoiceCatalog.resolveLocale(
            voices = voices,
            lang = request.language,
            country = request.country,
            variant = request.variant,
            fallback = settings.resolveDefaultLocale(),
        )

        pcmBridge.synthesize(
            text = request.charSequenceText ?: "",
            requestedVoiceName = resolvedVoiceName,
            targetLocale = resolvedLocale,
            speechRate = request.speechRate,
            pitch = request.pitch,
            allowFallback = settings.allowVoiceFallback,
            sink = SynthesisCallbackSink(callback),
        )
    }

    override fun onStop() {
        pcmBridge.stop()
    }
}
