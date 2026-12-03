package io.github.chenye.genaitts.tts

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class GoogleVoiceCandidate(
    val name: String,
    val locale: Locale,
    val isNetworkConnectionRequired: Boolean,
    val features: Set<String>,
) {
    val isInstalled: Boolean
        get() = !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)

    val isLocalName: Boolean
        get() = name.endsWith("-local", ignoreCase = true)
}

interface SynthesisSink {
    val maxBufferSize: Int
    fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int
    fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int
    fun done(): Int
    fun error(errorCode: Int)
    fun hasStarted(): Boolean
    fun hasFinished(): Boolean
}

class SynthesisCallbackSink(
    private val callback: SynthesisCallback,
) : SynthesisSink {
    override val maxBufferSize: Int
        get() = callback.maxBufferSize

    override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int =
        callback.start(sampleRateInHz, audioFormat, channelCount)

    override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int =
        callback.audioAvailable(buffer, offset, length)

    override fun done(): Int = callback.done()

    override fun error(errorCode: Int) = callback.error(errorCode)

    override fun hasStarted(): Boolean = callback.hasStarted()

    override fun hasFinished(): Boolean = callback.hasFinished()
}

internal sealed interface BridgeEvent {
    data class BeginSynthesis(
        val sampleRateInHz: Int,
        val audioFormat: Int,
        val channelCount: Int,
    ) : BridgeEvent

    data class AudioChunk(val audio: ByteArray) : BridgeEvent
    data object Done : BridgeEvent
    data class Error(val errorCode: Int) : BridgeEvent
    data object Stopped : BridgeEvent
}

class GoogleTtsPcmBridge(
    private val context: Context,
) {
    private val initLock = Any()
    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var initialized = false
    @Volatile
    private var shutdownFlag = false

    private val cancelled = AtomicBoolean(false)
    private val activeUtterances = ConcurrentHashMap<String, LinkedBlockingQueue<BridgeEvent>>()

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) = Unit

        override fun onBeginSynthesis(
            utteranceId: String,
            sampleRateInHz: Int,
            audioFormat: Int,
            channelCount: Int,
        ) {
            activeUtterances[utteranceId]?.offer(
                BridgeEvent.BeginSynthesis(sampleRateInHz, audioFormat, channelCount),
            )
        }

        override fun onAudioAvailable(utteranceId: String, audio: ByteArray) {
            if (audio.isEmpty()) return
            activeUtterances[utteranceId]?.offer(BridgeEvent.AudioChunk(audio))
        }

        override fun onDone(utteranceId: String) {
            activeUtterances[utteranceId]?.offer(BridgeEvent.Done)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String) {
            activeUtterances[utteranceId]?.offer(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))
        }

        override fun onError(utteranceId: String, errorCode: Int) {
            activeUtterances[utteranceId]?.offer(BridgeEvent.Error(errorCode))
        }

        override fun onStop(utteranceId: String, interrupted: Boolean) {
            activeUtterances[utteranceId]?.offer(BridgeEvent.Stopped)
        }
    }

    private fun ensureTts(): TextToSpeech? = synchronized(initLock) {
        if (shutdownFlag) return null
        tts?.takeIf { initialized }?.let { return it }

        val latch = CountDownLatch(1)
        var statusResult = TextToSpeech.ERROR
        val created = runCatching {
            TextToSpeech(
                context.applicationContext,
                { status ->
                    statusResult = status
                    latch.countDown()
                },
                MlKitVoiceRepository.GOOGLE_TTS_PACKAGE,
            )
        }.getOrNull() ?: return null

        val completed = runCatching { latch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!completed || statusResult != TextToSpeech.SUCCESS) {
            runCatching { created.shutdown() }.let { }
            return null
        }

        created.setOnUtteranceProgressListener(progressListener)
        tts = created
        initialized = true
        return created
    }

    fun queryGoogleVoices(): List<GoogleVoiceCandidate> {
        val engine = ensureTts() ?: return emptyList()
        return runCatching {
            engine.voices.orEmpty().map { voice ->
                GoogleVoiceCandidate(
                    name = voice.name,
                    locale = voice.locale,
                    isNetworkConnectionRequired = voice.isNetworkConnectionRequired,
                    features = voice.features ?: emptySet(),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun synthesize(
        text: CharSequence,
        requestedVoiceName: String?,
        targetLocale: Locale,
        speechRate: Int,
        pitch: Int,
        allowFallback: Boolean,
        sink: SynthesisSink,
    ) {
        cancelled.set(false)
        val terminalCalled = AtomicBoolean(false)

        fun finishDone() {
            if (terminalCalled.compareAndSet(false, true) && !sink.hasFinished()) {
                sink.done()
            }
        }

        fun finishError(errorCode: Int) {
            if (terminalCalled.compareAndSet(false, true) && !sink.hasFinished()) {
                sink.error(errorCode)
            }
        }

        val rawText = text.toString()
        if (rawText.isBlank()) {
            if (!sink.hasStarted()) {
                sink.start(DEFAULT_SAMPLE_RATE_HZ, AudioFormat.ENCODING_PCM_16BIT, DEFAULT_CHANNEL_COUNT)
            }
            finishDone()
            return
        }

        val engine = ensureTts()
        if (engine == null) {
            finishError(TextToSpeech.ERROR_SERVICE)
            return
        }

        val rawVoices: Set<Voice> = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
        val candidates = rawVoices.map { voice ->
            GoogleVoiceCandidate(
                name = voice.name,
                locale = voice.locale,
                isNetworkConnectionRequired = voice.isNetworkConnectionRequired,
                features = voice.features ?: emptySet(),
            )
        }
        val matchedCandidate = matchGoogleVoice(
            candidates = candidates,
            targetVoiceName = requestedVoiceName,
            targetLocale = targetLocale,
            allowFallback = allowFallback,
        )
        val matchedVoice = matchedCandidate?.let { picked ->
            rawVoices.firstOrNull { it.name == picked.name }
        }
        if (matchedVoice == null) {
            finishError(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            return
        }

        val voiceStatus = runCatching { engine.setVoice(matchedVoice) }.getOrDefault(TextToSpeech.ERROR)
        if (voiceStatus == TextToSpeech.ERROR) {
            finishError(TextToSpeech.ERROR_SYNTHESIS)
            return
        }

        val normalizedRate = (speechRate / 100f).coerceIn(MIN_PROSODY_FACTOR, MAX_PROSODY_FACTOR)
        val normalizedPitch = (pitch / 100f).coerceIn(MIN_PROSODY_FACTOR, MAX_PROSODY_FACTOR)
        engine.setSpeechRate(normalizedRate)
        engine.setPitch(normalizedPitch)

        val params = Bundle().apply {
            putString(DISABLE_VOICE_FALLBACK_KEY, "true")
        }

        val tempFile = runCatching {
            File.createTempFile("genaitts_", ".wav", context.cacheDir)
        }.getOrNull()
        if (tempFile == null) {
            finishError(TextToSpeech.ERROR_OUTPUT)
            return
        }

        val utteranceId = UUID.randomUUID().toString()
        val queue = LinkedBlockingQueue<BridgeEvent>()
        activeUtterances[utteranceId] = queue

        try {
            val enqueueStatus = engine.synthesizeToFile(rawText, params, tempFile, utteranceId)
            if (enqueueStatus != TextToSpeech.SUCCESS) {
                finishError(TextToSpeech.ERROR_SYNTHESIS)
                return
            }

            val started = sink.hasStarted()
            driveSynthesisEvents(
                queue = queue,
                sink = sink,
                initialStarted = started,
                isCancelled = { cancelled.get() },
                onCancelEngine = {
                    cancelled.set(true)
                    runCatching { engine.stop() }.let { }
                },
                terminalCalled = terminalCalled,
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            finishDone()
        } finally {
            activeUtterances.remove(utteranceId)
            runCatching { tempFile.delete() }.let { }
        }
    }

    fun stop() {
        cancelled.set(true)
        for (queue in activeUtterances.values) {
            queue.offer(BridgeEvent.Stopped)
        }
        runCatching { tts?.stop() }.let { }
    }

    fun shutdown() {
        shutdownFlag = true
        stop()
        synchronized(initLock) {
            val existing = tts
            tts = null
            initialized = false
            runCatching { existing?.shutdown() }.let { }
        }
    }

    companion object {
        const val DISABLE_VOICE_FALLBACK_KEY = "com.google.android.tts:DisableVoiceSelectionFallback"
        const val DEFAULT_SAMPLE_RATE_HZ = 24_000
        const val DEFAULT_CHANNEL_COUNT = 1
        private const val INIT_TIMEOUT_MS = 10_000L
        private const val EVENT_POLL_TIMEOUT_MS = 60_000L
        private const val MIN_PROSODY_FACTOR = 0.1f
        private const val MAX_PROSODY_FACTOR = 4.0f

        internal fun driveSynthesisEvents(
            queue: LinkedBlockingQueue<BridgeEvent>,
            sink: SynthesisSink,
            initialStarted: Boolean = sink.hasStarted(),
            isCancelled: () -> Boolean,
            onCancelEngine: () -> Unit,
            terminalCalled: AtomicBoolean = AtomicBoolean(false),
            pollTimeoutMs: Long = EVENT_POLL_TIMEOUT_MS,
        ) {
            fun finishDone() {
                if (terminalCalled.compareAndSet(false, true) && !sink.hasFinished()) {
                    sink.done()
                }
            }

            fun finishError(errorCode: Int) {
                if (terminalCalled.compareAndSet(false, true) && !sink.hasFinished()) {
                    sink.error(errorCode)
                }
            }

            var started = initialStarted
            while (true) {
                if (isCancelled()) {
                    finishDone()
                    break
                }
                val event = queue.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                if (event == null) {
                    finishError(TextToSpeech.ERROR_NETWORK_TIMEOUT)
                    break
                }
                when (event) {
                    is BridgeEvent.BeginSynthesis -> {
                        if (!started) {
                            val rc = sink.start(event.sampleRateInHz, event.audioFormat, event.channelCount)
                            started = true
                            if (rc != TextToSpeech.SUCCESS) {
                                onCancelEngine()
                                finishDone()
                                break
                            }
                        }
                    }
                    is BridgeEvent.AudioChunk -> {
                        if (!started) {
                            val rc = sink.start(
                                DEFAULT_SAMPLE_RATE_HZ,
                                AudioFormat.ENCODING_PCM_16BIT,
                                DEFAULT_CHANNEL_COUNT,
                            )
                            started = true
                            if (rc != TextToSpeech.SUCCESS) {
                                onCancelEngine()
                                finishDone()
                                break
                            }
                        }
                        val chunkResult = streamPcmToCallback(
                            audio = event.audio,
                            maxBufferSize = sink.maxBufferSize,
                            isCancelled = isCancelled,
                            writeChunk = { buf, offset, len -> sink.audioAvailable(buf, offset, len) },
                        )
                        if (chunkResult != TextToSpeech.SUCCESS) {
                            onCancelEngine()
                            finishDone()
                            break
                        }
                    }
                    is BridgeEvent.Done -> {
                        if (!started) {
                            sink.start(
                                DEFAULT_SAMPLE_RATE_HZ,
                                AudioFormat.ENCODING_PCM_16BIT,
                                DEFAULT_CHANNEL_COUNT,
                            )
                            started = true
                        }
                        finishDone()
                        break
                    }
                    is BridgeEvent.Error -> {
                        finishError(event.errorCode)
                        break
                    }
                    is BridgeEvent.Stopped -> {
                        finishDone()
                        break
                    }
                }
            }
        }

        fun streamPcmToCallback(
            audio: ByteArray,
            maxBufferSize: Int,
            isCancelled: () -> Boolean,
            writeChunk: (ByteArray, Int, Int) -> Int,
        ): Int {
            if (audio.isEmpty()) return TextToSpeech.SUCCESS
            val chunkLimit = maxBufferSize.coerceAtLeast(1)
            var offset = 0
            while (offset < audio.size) {
                if (isCancelled()) return TextToSpeech.STOPPED
                val len = minOf(chunkLimit, audio.size - offset)
                val status = writeChunk(audio, offset, len)
                if (status != TextToSpeech.SUCCESS) {
                    return status
                }
                offset += len
            }
            return TextToSpeech.SUCCESS
        }

        fun matchGoogleVoice(
            candidates: Collection<GoogleVoiceCandidate>,
            targetVoiceName: String?,
            targetLocale: Locale,
            allowFallback: Boolean,
        ): GoogleVoiceCandidate? {
            val installed = candidates.filter { it.isInstalled }
            if (installed.isEmpty()) return null

            val cleanTarget = targetVoiceName?.trim()?.takeIf { it.isNotEmpty() }
            val targetStar = MlKitVoiceRepository.extractStarToken(cleanTarget)
            val targetLang = targetLocale.language
            val targetCountry = targetLocale.country

            if (cleanTarget != null) {
                val exactMatches = installed.filter { candidate ->
                    candidate.name.equals(cleanTarget, ignoreCase = true) ||
                        candidate.name.removeSuffix("-local").equals(
                            cleanTarget.removeSuffix("-local"),
                            ignoreCase = true,
                        )
                }
                if (exactMatches.isNotEmpty()) {
                    return pickBestCandidate(exactMatches, targetLang, targetCountry)
                }

                if (targetStar != null) {
                    val starMatches = installed.filter { candidate ->
                        MlKitVoiceRepository.extractStarToken(candidate.name) == targetStar &&
                            (targetLang.isEmpty() || candidate.locale.language.equals(targetLang, ignoreCase = true))
                    }
                    if (starMatches.isNotEmpty()) {
                        return pickBestCandidate(starMatches, targetLang, targetCountry)
                    }
                }
            }

            // If no explicit voice name was requested, prefer an installed starXX voice for the locale.
            val localeStarMatches = installed.filter { candidate ->
                MlKitVoiceRepository.extractStarToken(candidate.name) != null &&
                    (targetLang.isEmpty() || candidate.locale.language.equals(targetLang, ignoreCase = true))
            }
            if (cleanTarget == null && localeStarMatches.isNotEmpty()) {
                return pickBestCandidate(localeStarMatches, targetLang, targetCountry)
            }

            if (!allowFallback) {
                return null
            }

            if (localeStarMatches.isNotEmpty()) {
                return pickBestCandidate(localeStarMatches, targetLang, targetCountry)
            }

            val languageMatches = installed.filter { candidate ->
                targetLang.isEmpty() || candidate.locale.language.equals(targetLang, ignoreCase = true)
            }
            if (languageMatches.isNotEmpty()) {
                return pickBestCandidate(languageMatches, targetLang, targetCountry)
            }

            return pickBestCandidate(installed, targetLang, targetCountry)
        }

        private fun pickBestCandidate(
            candidates: List<GoogleVoiceCandidate>,
            targetLang: String,
            targetCountry: String,
        ): GoogleVoiceCandidate? = candidates.maxWithOrNull(
            compareBy<GoogleVoiceCandidate>(
                { it.isLocalName },
                { !it.isNetworkConnectionRequired },
                { targetLang.isNotEmpty() && it.locale.language.equals(targetLang, ignoreCase = true) },
                { targetCountry.isNotEmpty() && it.locale.country.equals(targetCountry, ignoreCase = true) },
            ),
        )
    }
}
