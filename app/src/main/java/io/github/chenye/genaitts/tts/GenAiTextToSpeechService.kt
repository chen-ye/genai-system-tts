package io.github.chenye.genaitts.tts

import android.os.Looper
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import io.github.chenye.genaitts.storage.TtsPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

object VoiceCatalogSnapshotStore {
    private val latestVoices = AtomicReference<List<AdvertisedVoice>>(emptyList())

    fun hasSnapshot(): Boolean = latestVoices.get().isNotEmpty()

    fun hydrate(preferences: TtsPreferences): List<AdvertisedVoice> {
        val current = latestVoices.get()
        if (current.isNotEmpty()) return current
        val cached = preferences.getCachedVoiceCatalog()
        if (cached.isNotEmpty()) {
            latestVoices.compareAndSet(emptyList(), cached)
            return latestVoices.get()
        }
        return emptyList()
    }

    fun update(
        voices: List<AdvertisedVoice>,
        preferences: TtsPreferences? = null,
    ) {
        if (voices.isEmpty()) return
        latestVoices.set(voices)
        if (preferences != null) {
            val existingCached = preferences.getCachedVoiceCatalog()
            val shouldPersist = voices.any { it.installed } || existingCached.none { it.installed }
            if (shouldPersist) {
                preferences.setCachedVoiceCatalog(voices)
            }
        }
    }

    fun getOrDefault(
        defaultLocale: Locale,
        preferences: TtsPreferences? = null,
    ): List<AdvertisedVoice> {
        val current = latestVoices.get()
        if (current.isNotEmpty()) return current
        if (preferences != null) {
            val hydrated = hydrate(preferences)
            if (hydrated.isNotEmpty()) return hydrated
        }
        return VoiceCatalog.buildAdvertisedVoices(
            mlKitVoices = emptyList(),
            googleCandidates = emptyList(),
            defaultLocale = defaultLocale,
        )
    }

    internal fun clearForTesting() {
        latestVoices.set(emptyList())
    }
}

internal class VoiceCatalogController(
    private val preferences: TtsPreferences,
    private val discoverMlKitVoices: suspend (Locale) -> List<GenAiVoiceDescriptor>,
    private val queryGoogleVoices: suspend () -> List<GoogleVoiceCandidate>,
    private val scope: CoroutineScope,
    private val snapshotStore: VoiceCatalogSnapshotStore = VoiceCatalogSnapshotStore,
    private val canBlockForInitialRefresh: () -> Boolean = { false },
    private val initialRefreshTimeoutMs: Long = INITIAL_REFRESH_WAIT_MS,
) {
    private val mlKitVoicesRef = AtomicReference<List<GenAiVoiceDescriptor>>(emptyList())
    private val googleVoicesRef = AtomicReference<List<GoogleVoiceCandidate>>(emptyList())
    private val catalogLocaleRef = AtomicReference<Locale?>(null)
    @Volatile
    private var initialRefreshJob: Job? = null

    fun hydrateFromCache(): List<AdvertisedVoice> = snapshotStore.hydrate(preferences)

    fun startInitialRefresh(preferredLocale: Locale) {
        catalogLocaleRef.set(preferredLocale)
        initialRefreshJob = scope.launch {
            refreshCatalog(preferredLocale)
        }
    }

    suspend fun refreshCatalog(preferredLocale: Locale) = coroutineScope {
        catalogLocaleRef.set(preferredLocale)
        val mlKitDeferred = async { runCatching { discoverMlKitVoices(preferredLocale) }.getOrDefault(emptyList()) }
        val googleDeferred = async { runCatching { queryGoogleVoices() }.getOrDefault(emptyList()) }

        val discoveredMlKit = mlKitDeferred.await()
        val discoveredGoogle = googleDeferred.await()

        if (discoveredMlKit.isNotEmpty()) {
            mlKitVoicesRef.set(discoveredMlKit)
        }
        if (discoveredGoogle.isNotEmpty()) {
            googleVoicesRef.set(discoveredGoogle)
        }

        val mlKitVoices = mlKitVoicesRef.get()
        val googleVoices = googleVoicesRef.get()
        if (mlKitVoices.isNotEmpty() || googleVoices.isNotEmpty()) {
            val voices = VoiceCatalog.buildAdvertisedVoices(
                mlKitVoices = mlKitVoices,
                googleCandidates = googleVoices,
                defaultLocale = preferredLocale,
            )
            snapshotStore.update(voices, preferences)
        }
    }

    fun currentAdvertisedVoices(): List<AdvertisedVoice> {
        val defaultLocale = preferences.resolveDefaultLocale()
        val lastCatalogLocale = catalogLocaleRef.get()
        if (lastCatalogLocale != null && lastCatalogLocale != defaultLocale) {
            catalogLocaleRef.set(defaultLocale)
            scope.launch {
                refreshCatalog(defaultLocale)
            }
        }

        var mlKitVoices = mlKitVoicesRef.get()
        var googleCandidates = googleVoicesRef.get()
        if (mlKitVoices.isEmpty() && googleCandidates.isEmpty()) {
            if (!snapshotStore.hasSnapshot()) {
                snapshotStore.hydrate(preferences)
            }
            if (!snapshotStore.hasSnapshot() && canBlockForInitialRefresh()) {
                val job = initialRefreshJob
                if (job != null && job.isActive) {
                    runBlocking {
                        withTimeoutOrNull(initialRefreshTimeoutMs) {
                            job.join()
                        }
                    }
                    mlKitVoices = mlKitVoicesRef.get()
                    googleCandidates = googleVoicesRef.get()
                }
            }
            if (mlKitVoices.isEmpty() && googleCandidates.isEmpty()) {
                return snapshotStore.getOrDefault(defaultLocale, preferences)
            }
        }

        val voices = VoiceCatalog.buildAdvertisedVoices(
            mlKitVoices = mlKitVoices,
            googleCandidates = googleCandidates,
            defaultLocale = defaultLocale,
        )
        snapshotStore.update(voices, preferences)
        return voices
    }

    companion object {
        const val INITIAL_REFRESH_WAIT_MS = 1_500L
    }
}

class GenAiTextToSpeechService : TextToSpeechService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var preferences: TtsPreferences
    private lateinit var mlKitRepository: MlKitVoiceRepository
    private lateinit var pcmBridge: GoogleTtsPcmBridge
    private lateinit var catalogController: VoiceCatalogController

    private val activeLocaleRef = AtomicReference(Locale.US)
    private val activeVoiceNameRef = AtomicReference<String?>(null)

    override fun onCreate() {
        // TextToSpeechService.onCreate() invokes onLoadLanguage() synchronously,
        // so dependencies read by onLoadLanguage() must be initialized before super.onCreate().
        preferences = TtsPreferences.getInstance(applicationContext)
        mlKitRepository = MlKitVoiceRepository(applicationContext)
        pcmBridge = GoogleTtsPcmBridge(applicationContext)
        catalogController = VoiceCatalogController(
            preferences = preferences,
            discoverMlKitVoices = { locale -> mlKitRepository.discoverVoices(locale).voices },
            queryGoogleVoices = { pcmBridge.queryGoogleVoices() },
            scope = serviceScope,
            canBlockForInitialRefresh = {
                runCatching { Looper.myLooper() != Looper.getMainLooper() }.getOrDefault(false)
            },
        )
        catalogController.hydrateFromCache()

        val defaultLocale = preferences.resolveDefaultLocale()
        activeLocaleRef.set(defaultLocale)
        activeVoiceNameRef.set(preferences.getSelectedVoiceName())

        super.onCreate()

        catalogController.startInitialRefresh(defaultLocale)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        pcmBridge.shutdown()
        mlKitRepository.close()
        super.onDestroy()
    }

    private fun currentAdvertisedVoices(): List<AdvertisedVoice> =
        catalogController.currentAdvertisedVoices()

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
            multiSentenceProsodyEnabled = settings.multiSentenceProsodyEnabled,
            sink = SynthesisCallbackSink(callback),
        )
    }

    override fun onStop() {
        pcmBridge.stop()
    }
}
