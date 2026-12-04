package io.github.chenye.genaitts.tts

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    fun rangeStart(markerInFrames: Int, start: Int, end: Int)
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

    override fun rangeStart(markerInFrames: Int, start: Int, end: Int) =
        callback.rangeStart(markerInFrames, start, end)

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

    data class RangeStart(
        val markerInFrames: Int,
        val start: Int,
        val end: Int,
    ) : BridgeEvent

    data object Done : BridgeEvent
    data class Error(val errorCode: Int) : BridgeEvent
    data object Stopped : BridgeEvent
}

internal data class WavInfo(
    val sampleRateHz: Int,
    val audioFormat: Int,
    val channelCount: Int,
    val dataOffset: Long,
    val dataSize: Long,
)

internal enum class RangeStartOrder {
    STANDARD,
    AOSP_SWAPPED,
}

internal data class UtteranceSession(
    val textLength: Int,
    val queue: LinkedBlockingQueue<BridgeEvent> = LinkedBlockingQueue(),
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    @Volatile var detectedRangeStartOrder: RangeStartOrder? = null,
)

internal interface BridgeTtsHandle {
    fun bindVoice(voiceName: String): Boolean
    fun applyProsody(speechRate: Float, pitch: Float)
    fun synthesizeToFile(
        text: String,
        textProtoBytes: ByteArray?,
        tempFile: File,
        utteranceId: String,
    ): Int
    fun stop()
}

internal sealed interface SynthesisAttemptResult {
    data object Completed : SynthesisAttemptResult
    data class Failed(
        val errorCode: Int,
        val canFallback: Boolean,
    ) : SynthesisAttemptResult
}

internal class StarRangeAdjuster(
    voiceName: String?,
    initialSampleRateHz: Int = GoogleTtsPcmBridge.DEFAULT_SAMPLE_RATE_HZ,
    private val silenceThreshold: Int = DEFAULT_SILENCE_THRESHOLD,
) {
    val isEnabled: Boolean = isStarVoice(voiceName)
    private var sampleRateHz: Int = initialSampleRateHz.coerceAtLeast(1)
    var streamedFrames: Long = 0L
        private set
    var firstActiveFrame: Long? = null
        private set
    private var firstQuantizedAtStepHandled: Boolean = false
    private var lastEmittedFrame: Long? = null

    val stepFrames: Int
        get() = (sampleRateHz / 5).coerceAtLeast(1)

    fun updateSampleRate(sampleRateInHz: Int) {
        if (sampleRateInHz > 0) {
            sampleRateHz = sampleRateInHz
        }
    }

    fun onPcmFrames(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
        audioFormat: Int = AudioFormat.ENCODING_PCM_16BIT,
        channelCount: Int = GoogleTtsPcmBridge.DEFAULT_CHANNEL_COUNT,
    ) {
        if (length <= 0) return
        val channels = channelCount.coerceAtLeast(1)
        val bpf = GoogleTtsPcmBridge.bytesPerFrame(audioFormat, channels)
        val frameCount = length / bpf
        if (frameCount <= 0) return

        if (isEnabled && firstActiveFrame == null) {
            val activeOffset = findFirstActiveFrameOffset(
                buffer = buffer,
                offset = offset,
                frameCount = frameCount,
                audioFormat = audioFormat,
                channels = channels,
                silenceThreshold = silenceThreshold,
            )
            if (activeOffset >= 0) {
                firstActiveFrame = streamedFrames + activeOffset.toLong()
            }
        }
        streamedFrames += frameCount.toLong()
    }

    fun shouldBufferForOnset(): Boolean =
        isEnabled && firstActiveFrame == null && streamedFrames < stepFrames.toLong()

    fun adjustRangeStart(event: BridgeEvent.RangeStart): BridgeEvent.RangeStart {
        if (!isEnabled) return event
        val adjustedMarker = adjustMarker(event.markerInFrames)
        return if (adjustedMarker == event.markerInFrames) {
            event
        } else {
            event.copy(markerInFrames = adjustedMarker)
        }
    }

    fun adjustMarker(markerInFrames: Int): Int {
        if (!isEnabled || markerInFrames < 0) return markerInFrames
        val step = stepFrames.toLong()
        val marker = markerInFrames.toLong()
        if (marker < step - QUANTIZATION_TOLERANCE_FRAMES) {
            lastEmittedFrame = maxOf(lastEmittedFrame ?: 0L, marker)
            return markerInFrames
        }
        val k = (marker + step / 2L) / step
        val nearestMultiple = k * step
        if (kotlin.math.abs(marker - nearestMultiple) > QUANTIZATION_TOLERANCE_FRAMES) {
            lastEmittedFrame = maxOf(lastEmittedFrame ?: 0L, marker)
            return markerInFrames
        }

        val halfStep = step / 2L
        val activeFrame = firstActiveFrame
        val floorFrame = lastEmittedFrame ?: 0L
        val target = if (!firstQuantizedAtStepHandled && nearestMultiple == step) {
            firstQuantizedAtStepHandled = true
            val onsetOrCentered = if (activeFrame != null && activeFrame < marker) {
                activeFrame
            } else {
                (marker - halfStep).coerceAtLeast(0L)
            }
            onsetOrCentered.coerceAtLeast(floorFrame)
        } else {
            val centered = (marker - halfStep).coerceAtLeast(0L)
            val clampedActiveFrame = activeFrame?.let { minOf(it, marker) } ?: 0L
            maxOf(centered, clampedActiveFrame, floorFrame)
        }
        lastEmittedFrame = target
        return target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    companion object {
        const val DEFAULT_SILENCE_THRESHOLD = 130
        private const val QUANTIZATION_TOLERANCE_FRAMES = 2L

        fun isStarVoice(voiceName: String?): Boolean {
            if (voiceName.isNullOrBlank()) return false
            return voiceName.contains("-star", ignoreCase = true) ||
                MlKitVoiceRepository.extractStarToken(voiceName) != null
        }

        private fun findFirstActiveFrameOffset(
            buffer: ByteArray,
            offset: Int,
            frameCount: Int,
            audioFormat: Int,
            channels: Int,
            silenceThreshold: Int,
        ): Int {
            when (audioFormat) {
                AudioFormat.ENCODING_PCM_8BIT -> {
                    for (f in 0 until frameCount) {
                        val frameOffset = offset + f * channels
                        for (ch in 0 until channels) {
                            val unsignedSample = buffer[frameOffset + ch].toInt() and 0xFF
                            if (kotlin.math.abs(unsignedSample - 128) * 256 >= silenceThreshold) {
                                return f
                            }
                        }
                    }
                }
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val bytesPerSample = 4
                    val bpf = bytesPerSample * channels
                    for (f in 0 until frameCount) {
                        val frameOffset = offset + f * bpf
                        for (ch in 0 until channels) {
                            val sOff = frameOffset + ch * bytesPerSample
                            val bits = (buffer[sOff].toInt() and 0xFF) or
                                ((buffer[sOff + 1].toInt() and 0xFF) shl 8) or
                                ((buffer[sOff + 2].toInt() and 0xFF) shl 16) or
                                ((buffer[sOff + 3].toInt() and 0xFF) shl 24)
                            val sample = Float.fromBits(bits)
                            if (sample.isFinite() && kotlin.math.abs(sample) * 32_768f >= silenceThreshold) {
                                return f
                            }
                        }
                    }
                }
                else -> {
                    val bytesPerSample = 2
                    val bpf = bytesPerSample * channels
                    for (f in 0 until frameCount) {
                        val frameOffset = offset + f * bpf
                        for (ch in 0 until channels) {
                            val sOff = frameOffset + ch * bytesPerSample
                            val lo = buffer[sOff].toInt() and 0xFF
                            val hi = buffer[sOff + 1].toInt()
                            val sample = (hi shl 8) or lo
                            if (kotlin.math.abs(sample) >= silenceThreshold) {
                                return f
                            }
                        }
                    }
                }
            }
            return -1
        }
    }
}

internal class PcmFrameAligner(initialBytesPerFrame: Int = 2) {
    private var bytesPerFrame: Int = initialBytesPerFrame.coerceAtLeast(1)
    private var carry = ByteArray(bytesPerFrame)
    private var carryLen = 0

    fun currentBytesPerFrame(): Int = bytesPerFrame

    fun pendingByteCount(): Int = carryLen

    fun updateBytesPerFrame(newBytesPerFrame: Int) {
        val clamped = newBytesPerFrame.coerceAtLeast(1)
        if (clamped == bytesPerFrame) return
        bytesPerFrame = clamped
        if (clamped > carry.size) {
            carry = carry.copyOf(clamped)
        }
        if (carryLen > clamped) {
            carryLen = clamped
        }
    }

    fun streamAligned(
        audio: ByteArray,
        offset: Int = 0,
        length: Int = audio.size - offset,
        maxBufferSize: Int,
        isCancelled: () -> Boolean,
        writeChunk: (ByteArray, Int, Int) -> Int,
    ): Int {
        if (length <= 0) return TextToSpeech.SUCCESS
        val bpf = bytesPerFrame
        val chunkLimit = if (maxBufferSize >= bpf) {
            (maxBufferSize / bpf) * bpf
        } else {
            bpf
        }
        var srcOffset = offset
        var remaining = length

        if (carryLen > 0) {
            val needed = minOf(bpf - carryLen, remaining)
            System.arraycopy(audio, srcOffset, carry, carryLen, needed)
            carryLen += needed
            srcOffset += needed
            remaining -= needed
            if (carryLen == bpf) {
                if (isCancelled()) return TextToSpeech.STOPPED
                val status = writeChunk(carry, 0, bpf)
                if (status != TextToSpeech.SUCCESS) return status
                carryLen = 0
            }
        }

        val alignedTotal = (remaining / bpf) * bpf
        var emittedFromSrc = 0
        while (emittedFromSrc < alignedTotal) {
            if (isCancelled()) return TextToSpeech.STOPPED
            val sliceLen = minOf(chunkLimit, alignedTotal - emittedFromSrc)
            val status = writeChunk(audio, srcOffset + emittedFromSrc, sliceLen)
            if (status != TextToSpeech.SUCCESS) return status
            emittedFromSrc += sliceLen
        }

        val trailing = remaining - alignedTotal
        if (trailing > 0) {
            System.arraycopy(audio, srcOffset + alignedTotal, carry, 0, trailing)
            carryLen = trailing
        }
        return TextToSpeech.SUCCESS
    }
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

    private val activeUtterances = ConcurrentHashMap<String, UtteranceSession>()
    private val stopGeneration = AtomicLong(0L)

    private class AndroidBridgeTtsHandle(
        val engine: TextToSpeech,
    ) : BridgeTtsHandle {
        override fun bindVoice(voiceName: String): Boolean {
            val voice = runCatching {
                engine.voices.orEmpty().firstOrNull { it.name == voiceName }
            }.getOrNull() ?: return false
            return runCatching { engine.setVoice(voice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
        }

        override fun applyProsody(speechRate: Float, pitch: Float) {
            engine.setSpeechRate(speechRate)
            engine.setPitch(pitch)
        }

        override fun synthesizeToFile(
            text: String,
            textProtoBytes: ByteArray?,
            tempFile: File,
            utteranceId: String,
        ): Int {
            val params = Bundle().apply {
                putString(DISABLE_VOICE_FALLBACK_KEY, "true")
                if (textProtoBytes != null) {
                    putByteArray(GoogleTtsTextProto.TEXT_PROTO_KEY, textProtoBytes)
                }
            }
            return runCatching {
                engine.synthesizeToFile(text, params, tempFile, utteranceId)
            }.getOrDefault(TextToSpeech.ERROR)
        }

        override fun stop() {
            runCatching { engine.stop() }.let { }
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) = Unit

        override fun onBeginSynthesis(
            utteranceId: String,
            sampleRateInHz: Int,
            audioFormat: Int,
            channelCount: Int,
        ) {
            bridgeLog {
                Log.d(TAG, "onBeginSynthesis id=$utteranceId sr=$sampleRateInHz fmt=$audioFormat ch=$channelCount")
            }
            activeUtterances[utteranceId]?.queue?.offer(
                BridgeEvent.BeginSynthesis(sampleRateInHz, audioFormat, channelCount),
            )
        }

        override fun onAudioAvailable(utteranceId: String, audio: ByteArray) {
            if (audio.isEmpty()) return
            activeUtterances[utteranceId]?.queue?.offer(BridgeEvent.AudioChunk(audio))
        }

        override fun onRangeStart(utteranceId: String, start: Int, end: Int, frame: Int) {
            val session = activeUtterances[utteranceId] ?: return
            if (session.cancelled.get()) return
            val event = normalizeRangeStart(
                session = session,
                start = start,
                end = end,
                frame = frame,
            ) ?: return
            bridgeLog {
                Log.d(
                    TAG,
                    "onRangeStart id=$utteranceId raw=($start,$end,$frame) -> " +
                        "marker=${event.markerInFrames} span=${event.start}..${event.end}",
                )
            }
            session.queue.offer(event)
        }

        override fun onDone(utteranceId: String) {
            bridgeLog { Log.d(TAG, "onDone id=$utteranceId") }
            activeUtterances[utteranceId]?.queue?.offer(BridgeEvent.Done)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String) {
            bridgeWarn("onError(legacy) id=$utteranceId")
            activeUtterances[utteranceId]?.queue?.offer(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))
        }

        override fun onError(utteranceId: String, errorCode: Int) {
            bridgeWarn("onError id=$utteranceId code=$errorCode")
            activeUtterances[utteranceId]?.queue?.offer(BridgeEvent.Error(errorCode))
        }

        override fun onStop(utteranceId: String, interrupted: Boolean) {
            bridgeWarn("onStop id=$utteranceId interrupted=$interrupted")
            activeUtterances[utteranceId]?.queue?.offer(BridgeEvent.Stopped)
        }
    }

    private fun ensureTts(): TextToSpeech? = synchronized(initLock) {
        if (shutdownFlag) return null
        tts?.takeIf { initialized }?.let { return it }

        val startMs = System.currentTimeMillis()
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
            bridgeWarn("ensureTts failed completed=$completed status=$statusResult")
            runCatching { created.shutdown() }.let { }
            return null
        }

        created.setOnUtteranceProgressListener(progressListener)
        tts = created
        initialized = true
        bridgeLog { Log.i(TAG, "ensureTts initialized in ${System.currentTimeMillis() - startMs}ms") }
        return created
    }

    private fun invalidateTts(deadEngine: TextToSpeech?) {
        synchronized(initLock) {
            val current = tts
            if (deadEngine == null || current === deadEngine) {
                tts = null
                initialized = false
                runCatching { current?.shutdown() }.let { }
                bridgeWarn("Invalidated Google TextToSpeech client")
            }
        }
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
        multiSentenceProsodyEnabled: Boolean = true,
        sink: SynthesisSink,
    ) {
        val startStopGeneration = stopGeneration.get()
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

        if (shutdownFlag) {
            finishError(TextToSpeech.ERROR_SERVICE)
            return
        }

        var engine = ensureTts()
        if (engine == null) {
            finishError(TextToSpeech.ERROR_SERVICE)
            return
        }

        var rawVoices: Set<Voice> = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
        if (rawVoices.isEmpty()) {
            bridgeWarn("Google TTS returned 0 voices; rebinding client once")
            invalidateTts(engine)
            engine = ensureTts()
            if (engine == null) {
                finishError(TextToSpeech.ERROR_SERVICE)
                return
            }
            rawVoices = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
        }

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
            bridgeWarn("No matching Google voice for req=$requestedVoiceName locale=$targetLocale")
            finishError(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            return
        }

        var voiceStatus = runCatching { engine.setVoice(matchedVoice) }.getOrDefault(TextToSpeech.ERROR)
        if (voiceStatus == TextToSpeech.ERROR) {
            bridgeWarn("setVoice(${matchedVoice.name}) failed; rebinding Google TTS client")
            invalidateTts(engine)
            engine = ensureTts()
            val reboundVoice = engine?.let { rebound ->
                runCatching { rebound.voices.orEmpty().firstOrNull { it.name == matchedVoice.name } }.getOrNull()
            }
            if (engine == null || reboundVoice == null) {
                finishError(TextToSpeech.ERROR_SYNTHESIS)
                return
            }
            voiceStatus = runCatching { engine.setVoice(reboundVoice) }.getOrDefault(TextToSpeech.ERROR)
            if (voiceStatus == TextToSpeech.ERROR) {
                finishError(TextToSpeech.ERROR_SYNTHESIS)
                return
            }
        }

        val normalizedRate = (speechRate / 100f).coerceIn(MIN_PROSODY_FACTOR, MAX_PROSODY_FACTOR)
        val normalizedPitch = (pitch / 100f).coerceIn(MIN_PROSODY_FACTOR, MAX_PROSODY_FACTOR)
        val useTextProto = GoogleTtsTextProto.shouldUseTextProto(rawText, multiSentenceProsodyEnabled)

        synthesizeWithFallback(
            rawText = rawText,
            matchedVoiceName = matchedVoice.name,
            normalizedRate = normalizedRate,
            normalizedPitch = normalizedPitch,
            useTextProto = useTextProto,
            sink = sink,
            terminalCalled = terminalCalled,
            initialHandle = AndroidBridgeTtsHandle(engine),
            initialVoiceBound = true,
            activeUtterances = activeUtterances,
            ensureHandle = { ensureTts()?.let(::AndroidBridgeTtsHandle) },
            invalidateHandle = { handle ->
                invalidateTts((handle as? AndroidBridgeTtsHandle)?.engine)
            },
            createTempFile = {
                runCatching {
                    File.createTempFile("genaitts_", ".wav", context.cacheDir)
                }.getOrNull()
            },
            isStopOrShutdown = { shutdownFlag || stopGeneration.get() != startStopGeneration },
            onFallbackWarning = { bridgeWarn(it) },
        )
    }

    fun stop() {
        stopGeneration.incrementAndGet()
        for (session in activeUtterances.values) {
            session.cancelled.set(true)
            session.queue.offer(BridgeEvent.Stopped)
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
        private const val TAG = "GoogleTtsPcmBridge"
        private const val INIT_TIMEOUT_MS = 10_000L
        private const val EVENT_POLL_TIMEOUT_MS = 60_000L
        private const val MIN_PROSODY_FACTOR = 0.1f
        private const val MAX_PROSODY_FACTOR = 4.0f
        private const val MAX_TAIL_READ_BUFFER_BYTES = 16_384L
        private const val MAX_PLAUSIBLE_WORD_SPAN_CHARS = 40

        private inline fun bridgeLog(block: () -> Unit) {
            runCatching { block() }.let { }
        }

        private fun bridgeWarn(message: String) {
            runCatching { Log.w(TAG, message) }.let { }
        }

        internal fun synthesizeWithFallback(
            rawText: String,
            matchedVoiceName: String,
            normalizedRate: Float,
            normalizedPitch: Float,
            useTextProto: Boolean,
            sink: SynthesisSink,
            terminalCalled: AtomicBoolean = AtomicBoolean(false),
            initialHandle: BridgeTtsHandle?,
            initialVoiceBound: Boolean = initialHandle != null,
            activeUtterances: ConcurrentHashMap<String, UtteranceSession>,
            ensureHandle: () -> BridgeTtsHandle?,
            invalidateHandle: (BridgeTtsHandle?) -> Unit,
            createTempFile: () -> File?,
            isStopOrShutdown: () -> Boolean,
            onFallbackWarning: (String) -> Unit = { bridgeWarn(it) },
            pollTimeoutMs: Long = EVENT_POLL_TIMEOUT_MS,
            utteranceIdFactory: () -> String = { UUID.randomUUID().toString() },
        ) {
            var activeHandle: BridgeTtsHandle? = initialHandle
            var voiceBoundOnActiveEngine = initialHandle != null && initialVoiceBound

            fun invalidateActiveHandle(deadHandle: BridgeTtsHandle?) {
                invalidateHandle(deadHandle)
                if (deadHandle == null || activeHandle === deadHandle) {
                    activeHandle = null
                }
                voiceBoundOnActiveEngine = false
            }

            runSynthesisWithTextProtoFallback(
                useTextProto = useTextProto,
                sink = sink,
                terminalCalled = terminalCalled,
                isCancelledOrShutdown = isStopOrShutdown,
                onFallbackWarning = onFallbackWarning,
            ) { withTextProto ->
                if (isStopOrShutdown()) {
                    return@runSynthesisWithTextProtoFallback SynthesisAttemptResult.Failed(
                        errorCode = TextToSpeech.ERROR_SERVICE,
                        canFallback = false,
                    )
                }

                var currentHandle = activeHandle
                if (currentHandle == null) {
                    voiceBoundOnActiveEngine = false
                    currentHandle = ensureHandle()
                    activeHandle = currentHandle
                }
                if (currentHandle == null) {
                    voiceBoundOnActiveEngine = false
                    return@runSynthesisWithTextProtoFallback SynthesisAttemptResult.Failed(
                        errorCode = TextToSpeech.ERROR_SERVICE,
                        canFallback = false,
                    )
                }

                if (!voiceBoundOnActiveEngine) {
                    if (!currentHandle.bindVoice(matchedVoiceName)) {
                        bridgeWarn("setVoice($matchedVoiceName) failed before synthesis (textProto=$withTextProto); rebinding once")
                        invalidateActiveHandle(currentHandle)
                        val rebound = ensureHandle()
                        activeHandle = rebound
                        voiceBoundOnActiveEngine = false
                        if (rebound == null || !rebound.bindVoice(matchedVoiceName)) {
                            voiceBoundOnActiveEngine = false
                            return@runSynthesisWithTextProtoFallback SynthesisAttemptResult.Failed(
                                errorCode = TextToSpeech.ERROR_SYNTHESIS,
                                canFallback = false,
                            )
                        }
                        currentHandle = rebound
                    }
                    voiceBoundOnActiveEngine = true
                }

                currentHandle.applyProsody(normalizedRate, normalizedPitch)
                val textProtoBytes = if (withTextProto) {
                    GoogleTtsTextProto.encode(
                        text = rawText,
                        speechRate = normalizedRate,
                        pitch = normalizedPitch,
                    )
                } else {
                    null
                }

                val tempFile = createTempFile()
                    ?: return@runSynthesisWithTextProtoFallback SynthesisAttemptResult.Failed(
                        errorCode = TextToSpeech.ERROR_OUTPUT,
                        canFallback = false,
                    )

                val utteranceId = utteranceIdFactory()
                val session = UtteranceSession(textLength = rawText.length)
                activeUtterances[utteranceId] = session

                try {
                    bridgeLog {
                        Log.i(
                            TAG,
                            "synthesizeToFile start id=$utteranceId voice=$matchedVoiceName " +
                                "len=${rawText.length} textProto=$withTextProto rate=$normalizedRate pitch=$normalizedPitch",
                        )
                    }
                    var enqueueStatus = currentHandle.synthesizeToFile(
                        text = rawText,
                        textProtoBytes = textProtoBytes,
                        tempFile = tempFile,
                        utteranceId = utteranceId,
                    )
                    var rebindVoiceBindFailed = false
                    if (enqueueStatus != TextToSpeech.SUCCESS) {
                        bridgeWarn("synthesizeToFile returned $enqueueStatus for id=$utteranceId (textProto=$withTextProto); rebinding once")
                        invalidateActiveHandle(currentHandle)
                        val rebound = ensureHandle()
                        activeHandle = rebound
                        voiceBoundOnActiveEngine = false
                        if (rebound != null && rebound.bindVoice(matchedVoiceName)) {
                            voiceBoundOnActiveEngine = true
                            currentHandle = rebound
                            rebound.applyProsody(normalizedRate, normalizedPitch)
                            enqueueStatus = rebound.synthesizeToFile(
                                text = rawText,
                                textProtoBytes = textProtoBytes,
                                tempFile = tempFile,
                                utteranceId = utteranceId,
                            )
                        } else {
                            voiceBoundOnActiveEngine = false
                            rebindVoiceBindFailed = true
                        }
                    }
                    if (enqueueStatus != TextToSpeech.SUCCESS) {
                        bridgeWarn("synthesizeToFile failed id=$utteranceId status=$enqueueStatus textProto=$withTextProto")
                        return@runSynthesisWithTextProtoFallback SynthesisAttemptResult.Failed(
                            errorCode = TextToSpeech.ERROR_SYNTHESIS,
                            canFallback = withTextProto &&
                                !rebindVoiceBindFailed &&
                                !session.cancelled.get() &&
                                !isStopOrShutdown(),
                        )
                    }

                    val boundHandle = currentHandle
                    val started = sink.hasStarted()
                    var deferredPreStartErrorCode: Int? = null
                    driveSynthesisEvents(
                        queue = session.queue,
                        sink = sink,
                        initialStarted = started,
                        tempFile = tempFile,
                        voiceName = matchedVoiceName,
                        isCancelled = { session.cancelled.get() },
                        onCancelEngine = {
                            session.cancelled.set(true)
                            boundHandle.stop()
                        },
                        onTimeout = {
                            bridgeWarn(
                                "Synthesis poll timeout id=$utteranceId voice=$matchedVoiceName " +
                                    "len=${rawText.length} fileLen=${tempFile.length()}",
                            )
                            invalidateActiveHandle(boundHandle)
                        },
                        onBeforePreStartError = if (withTextProto) {
                            { code ->
                                if (session.cancelled.get() || isStopOrShutdown()) {
                                    false
                                } else {
                                    deferredPreStartErrorCode = code
                                    true
                                }
                            }
                        } else {
                            null
                        },
                        terminalCalled = terminalCalled,
                        pollTimeoutMs = pollTimeoutMs,
                    )
                    val deferredError = deferredPreStartErrorCode
                    if (deferredError != null) {
                        SynthesisAttemptResult.Failed(
                            errorCode = deferredError,
                            canFallback = !session.cancelled.get() && !isStopOrShutdown(),
                        )
                    } else {
                        SynthesisAttemptResult.Completed
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    if (terminalCalled.compareAndSet(false, true) && !sink.hasFinished()) {
                        sink.done()
                    }
                    SynthesisAttemptResult.Completed
                } finally {
                    activeUtterances.remove(utteranceId)
                    runCatching { tempFile.delete() }.let { }
                }
            }
        }

        internal fun runSynthesisWithTextProtoFallback(
            useTextProto: Boolean,
            sink: SynthesisSink,
            terminalCalled: AtomicBoolean = AtomicBoolean(false),
            isCancelledOrShutdown: () -> Boolean = { false },
            onFallbackWarning: (String) -> Unit = { bridgeWarn(it) },
            runAttempt: (withTextProto: Boolean) -> SynthesisAttemptResult,
        ) {
            fun finishError(errorCode: Int) {
                if (terminalCalled.compareAndSet(false, true) && !sink.hasFinished()) {
                    sink.error(errorCode)
                }
            }

            val firstResult = runAttempt(useTextProto)
            if (firstResult !is SynthesisAttemptResult.Failed) {
                return
            }

            if (useTextProto &&
                firstResult.canFallback &&
                !isCancelledOrShutdown() &&
                !sink.hasStarted() &&
                !sink.hasFinished() &&
                !terminalCalled.get()
            ) {
                onFallbackWarning(
                    "TextProto synthesis failed (code=${firstResult.errorCode}); retrying once without TextProto",
                )
                val retryResult = runAttempt(false)
                if (retryResult is SynthesisAttemptResult.Failed) {
                    finishError(retryResult.errorCode)
                }
                return
            }

            finishError(firstResult.errorCode)
        }

        internal fun driveSynthesisEvents(
            queue: LinkedBlockingQueue<BridgeEvent>,
            sink: SynthesisSink,
            initialStarted: Boolean = sink.hasStarted(),
            tempFile: File? = null,
            voiceName: String? = null,
            isCancelled: () -> Boolean,
            onCancelEngine: () -> Unit,
            onTimeout: () -> Unit = {},
            onBeforePreStartError: ((Int) -> Boolean)? = null,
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
            var streamedPcmBytes = 0L
            var currentSampleRateHz = DEFAULT_SAMPLE_RATE_HZ
            var currentAudioFormat = AudioFormat.ENCODING_PCM_16BIT
            var currentChannelCount = DEFAULT_CHANNEL_COUNT
            val pendingRangeStarts = mutableListOf<BridgeEvent.RangeStart>()
            val frameAligner = PcmFrameAligner(
                bytesPerFrame(currentAudioFormat, currentChannelCount),
            )
            val starRangeAdjuster = StarRangeAdjuster(
                voiceName = voiceName,
                initialSampleRateHz = currentSampleRateHz,
            )

            fun flushPendingRangeStarts(force: Boolean = false) {
                if (!started || pendingRangeStarts.isEmpty()) return
                if (!force && starRangeAdjuster.shouldBufferForOnset()) return
                if (!terminalCalled.get() && !sink.hasFinished()) {
                    for (range in pendingRangeStarts) {
                        val adjusted = starRangeAdjuster.adjustRangeStart(range)
                        sink.rangeStart(adjusted.markerInFrames, adjusted.start, adjusted.end)
                    }
                }
                pendingRangeStarts.clear()
            }

            fun writeAudioChunkToSink(buf: ByteArray, offset: Int, len: Int): Int {
                val rc = sink.audioAvailable(buf, offset, len)
                if (rc == TextToSpeech.SUCCESS) {
                    starRangeAdjuster.onPcmFrames(
                        buffer = buf,
                        offset = offset,
                        length = len,
                        audioFormat = currentAudioFormat,
                        channelCount = currentChannelCount,
                    )
                }
                return rc
            }

            fun ensureStarted(sampleRateHz: Int, audioFormat: Int, channelCount: Int): Boolean {
                currentSampleRateHz = sampleRateHz
                currentAudioFormat = audioFormat
                currentChannelCount = channelCount
                starRangeAdjuster.updateSampleRate(sampleRateHz)
                frameAligner.updateBytesPerFrame(bytesPerFrame(audioFormat, channelCount))
                if (started) {
                    flushPendingRangeStarts()
                    return true
                }
                val rc = sink.start(sampleRateHz, audioFormat, channelCount)
                started = true
                if (rc != TextToSpeech.SUCCESS) {
                    pendingRangeStarts.clear()
                    onCancelEngine()
                    finishDone()
                    return false
                }
                flushPendingRangeStarts()
                return true
            }

            fun streamWavTail(file: File, wavInfo: WavInfo): Int = runCatching {
                streamFileTailToCallback(
                    file = file,
                    startOffset = wavInfo.dataOffset + streamedPcmBytes,
                    byteCount = wavInfo.dataSize - streamedPcmBytes,
                    maxBufferSize = sink.maxBufferSize,
                    isCancelled = isCancelled,
                    writeChunk = { buf, offset, len ->
                        val rc = frameAligner.streamAligned(
                            audio = buf,
                            offset = offset,
                            length = len,
                            maxBufferSize = sink.maxBufferSize,
                            isCancelled = isCancelled,
                            writeChunk = { aBuf, aOff, aLen ->
                                writeAudioChunkToSink(aBuf, aOff, aLen)
                            },
                        )
                        if (rc == TextToSpeech.SUCCESS) {
                            streamedPcmBytes += len.toLong()
                            flushPendingRangeStarts()
                        }
                        rc
                    },
                )
            }.getOrDefault(TextToSpeech.ERROR)

            while (true) {
                if (isCancelled()) {
                    if (started) {
                        flushPendingRangeStarts(force = true)
                    } else {
                        pendingRangeStarts.clear()
                    }
                    finishDone()
                    break
                }
                val event = queue.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                if (event == null) {
                    onTimeout()
                    val wavInfo = tempFile?.let { runCatching { parseWavInfo(it) }.getOrNull() }
                    if (wavInfo != null && wavInfo.dataSize > streamedPcmBytes) {
                        bridgeWarn(
                            "Recovering ${wavInfo.dataSize - streamedPcmBytes} WAV bytes from tempFile after poll timeout",
                        )
                        if (!ensureStarted(wavInfo.sampleRateHz, wavInfo.audioFormat, wavInfo.channelCount)) {
                            break
                        }
                        val tailResult = streamWavTail(tempFile, wavInfo)
                        if (tailResult == TextToSpeech.SUCCESS) {
                            flushPendingRangeStarts(force = true)
                            finishDone()
                            break
                        }
                    }
                    pendingRangeStarts.clear()
                    finishError(TextToSpeech.ERROR_NETWORK_TIMEOUT)
                    break
                }
                when (event) {
                    is BridgeEvent.BeginSynthesis -> {
                        if (!ensureStarted(event.sampleRateInHz, event.audioFormat, event.channelCount)) {
                            break
                        }
                    }
                    is BridgeEvent.AudioChunk -> {
                        if (!ensureStarted(
                                currentSampleRateHz,
                                currentAudioFormat,
                                currentChannelCount,
                            )
                        ) {
                            break
                        }
                        val chunkResult = frameAligner.streamAligned(
                            audio = event.audio,
                            offset = 0,
                            length = event.audio.size,
                            maxBufferSize = sink.maxBufferSize,
                            isCancelled = isCancelled,
                            writeChunk = { buf, offset, len ->
                                writeAudioChunkToSink(buf, offset, len)
                            },
                        )
                        if (chunkResult == TextToSpeech.SUCCESS) {
                            streamedPcmBytes += event.audio.size.toLong()
                            flushPendingRangeStarts()
                        } else {
                            pendingRangeStarts.clear()
                            onCancelEngine()
                            finishDone()
                            break
                        }
                    }
                    is BridgeEvent.RangeStart -> {
                        if (!terminalCalled.get() && !sink.hasFinished()) {
                            if (started && !starRangeAdjuster.shouldBufferForOnset()) {
                                val adjusted = starRangeAdjuster.adjustRangeStart(event)
                                sink.rangeStart(adjusted.markerInFrames, adjusted.start, adjusted.end)
                            } else {
                                pendingRangeStarts += event
                            }
                        }
                    }
                    is BridgeEvent.Done -> {
                        val wavInfo = tempFile?.let { runCatching { parseWavInfo(it) }.getOrNull() }
                        if (wavInfo != null && wavInfo.dataSize > streamedPcmBytes) {
                            if (!ensureStarted(wavInfo.sampleRateHz, wavInfo.audioFormat, wavInfo.channelCount)) {
                                break
                            }
                            val tailResult = streamWavTail(tempFile, wavInfo)
                            if (tailResult != TextToSpeech.SUCCESS) {
                                pendingRangeStarts.clear()
                                onCancelEngine()
                                finishDone()
                                break
                            }
                        }
                        if (!ensureStarted(
                                wavInfo?.sampleRateHz ?: currentSampleRateHz,
                                wavInfo?.audioFormat ?: currentAudioFormat,
                                wavInfo?.channelCount ?: currentChannelCount,
                            )
                        ) {
                            break
                        }
                        flushPendingRangeStarts(force = true)
                        finishDone()
                        break
                    }
                    is BridgeEvent.Error -> {
                        if (!started && !sink.hasStarted() && onBeforePreStartError?.invoke(event.errorCode) == true) {
                            pendingRangeStarts.clear()
                            break
                        }
                        if (started) {
                            flushPendingRangeStarts(force = true)
                        } else {
                            pendingRangeStarts.clear()
                        }
                        finishError(event.errorCode)
                        break
                    }
                    is BridgeEvent.Stopped -> {
                        if (started) {
                            flushPendingRangeStarts(force = true)
                        } else {
                            pendingRangeStarts.clear()
                        }
                        finishDone()
                        break
                    }
                }
            }
        }

        internal fun normalizeRangeStart(
            session: UtteranceSession,
            start: Int,
            end: Int,
            frame: Int,
        ): BridgeEvent.RangeStart? {
            if (session.textLength <= 0) return null
            val textLength = session.textLength
            val standardValid = start in 0 until end && end <= textLength && frame >= 0
            val swappedValid = end in 0 until frame && frame <= textLength && start >= 0

            if (swappedValid && !standardValid && session.detectedRangeStartOrder == null) {
                session.detectedRangeStartOrder = RangeStartOrder.AOSP_SWAPPED
            } else if (standardValid && !swappedValid && session.detectedRangeStartOrder == null) {
                session.detectedRangeStartOrder = RangeStartOrder.STANDARD
            }

            return normalizeRangeStart(
                textLength = textLength,
                start = start,
                end = end,
                frame = frame,
                preferredOrder = session.detectedRangeStartOrder,
            )
        }

        internal fun normalizeRangeStart(
            textLength: Int,
            start: Int,
            end: Int,
            frame: Int,
            preferredOrder: RangeStartOrder? = null,
        ): BridgeEvent.RangeStart? {
            if (textLength <= 0) return null
            // Standard UtteranceProgressListener contract: (start, end, frame).
            val standardValid = start in 0 until end && end <= textLength && frame >= 0
            // AOSP FileSynthesisCallback.rangeStart(markerInFrames, start, end) passes
            // (markerInFrames, start, end) directly into dispatchOnRangeStart(start, end, frame).
            val swappedValid = end in 0 until frame && frame <= textLength && start >= 0

            return when {
                swappedValid && !standardValid -> BridgeEvent.RangeStart(
                    markerInFrames = start,
                    start = end,
                    end = frame,
                )
                standardValid && !swappedValid -> BridgeEvent.RangeStart(
                    markerInFrames = frame,
                    start = start,
                    end = end,
                )
                standardValid && swappedValid -> {
                    val useSwapped = when (preferredOrder) {
                        RangeStartOrder.AOSP_SWAPPED -> true
                        RangeStartOrder.STANDARD -> false
                        null -> {
                            val standardWordLen = end - start
                            val swappedWordLen = frame - end
                            swappedWordLen <= MAX_PLAUSIBLE_WORD_SPAN_CHARS &&
                                (standardWordLen > MAX_PLAUSIBLE_WORD_SPAN_CHARS ||
                                    standardWordLen > swappedWordLen * 8)
                        }
                    }
                    if (useSwapped) {
                        BridgeEvent.RangeStart(
                            markerInFrames = start,
                            start = end,
                            end = frame,
                        )
                    } else {
                        BridgeEvent.RangeStart(
                            markerInFrames = frame,
                            start = start,
                            end = end,
                        )
                    }
                }
                else -> null
            }
        }

        internal fun parseWavInfo(file: File): WavInfo? {
            if (!file.isFile) return null
            val fileLength = file.length()
            if (fileLength < 12L) return null

            RandomAccessFile(file, "r").use { raf ->
                val riffHeader = readFullyOrNull(raf, 12) ?: return null
                if (!matchesFourCc(riffHeader, 0, "RIFF") || !matchesFourCc(riffHeader, 8, "WAVE")) {
                    return null
                }

                var foundFmt = false
                var sampleRateHz = DEFAULT_SAMPLE_RATE_HZ
                var audioFormat = AudioFormat.ENCODING_PCM_16BIT
                var channelCount = DEFAULT_CHANNEL_COUNT
                var foundData = false
                var dataOffset = 0L
                var dataSize = 0L

                while (raf.filePointer + 8L <= fileLength) {
                    val chunkHeader = readFullyOrNull(raf, 8) ?: break
                    val chunkSize = readLeUInt32(chunkHeader, 4)
                    val payloadOffset = raf.filePointer
                    val remainingInFile = (fileLength - payloadOffset).coerceAtLeast(0L)

                    if (matchesFourCc(chunkHeader, 0, "fmt ") && chunkSize >= 16L && remainingInFile >= 16L) {
                        val toRead = minOf(chunkSize, 26L).toInt()
                        val fmt = readFullyOrNull(raf, toRead)
                        if (fmt != null && fmt.size >= 16) {
                            val rawFormat = readLeUInt16(fmt, 0)
                            val channels = readLeUInt16(fmt, 2)
                            val sampleRate = readLeUInt32(fmt, 4).toInt()
                            val bitsPerSample = readLeUInt16(fmt, 14)
                            val effectiveFormat = if (rawFormat == 0xFFFE && fmt.size >= 26) {
                                readLeUInt16(fmt, 24)
                            } else {
                                rawFormat
                            }
                            if (sampleRate > 0) sampleRateHz = sampleRate
                            if (channels > 0) channelCount = channels
                            audioFormat = when {
                                bitsPerSample == 8 -> AudioFormat.ENCODING_PCM_8BIT
                                bitsPerSample == 32 && effectiveFormat == 3 -> AudioFormat.ENCODING_PCM_FLOAT
                                else -> AudioFormat.ENCODING_PCM_16BIT
                            }
                            foundFmt = true
                        }
                    } else if (matchesFourCc(chunkHeader, 0, "data")) {
                        dataOffset = payloadOffset
                        dataSize = minOf(chunkSize, remainingInFile).coerceAtLeast(0L)
                        foundData = true
                    }

                    if (foundFmt && foundData) break

                    val paddedSize = chunkSize + (chunkSize and 1L)
                    val nextOffset = payloadOffset + paddedSize
                    if (nextOffset <= payloadOffset || nextOffset > fileLength) break
                    raf.seek(nextOffset)
                }

                if (!foundData) return null
                return WavInfo(
                    sampleRateHz = sampleRateHz,
                    audioFormat = audioFormat,
                    channelCount = channelCount,
                    dataOffset = dataOffset,
                    dataSize = dataSize,
                )
            }
        }

        internal fun streamFileTailToCallback(
            file: File,
            startOffset: Long,
            byteCount: Long,
            maxBufferSize: Int,
            isCancelled: () -> Boolean,
            writeChunk: (ByteArray, Int, Int) -> Int,
        ): Int {
            if (byteCount <= 0L) return TextToSpeech.SUCCESS
            val chunkLimit = maxBufferSize.coerceAtLeast(1)
            val bufferSize = minOf(chunkLimit.toLong(), minOf(byteCount, MAX_TAIL_READ_BUFFER_BYTES)).toInt()
            val buffer = ByteArray(bufferSize)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(startOffset)
                var remaining = byteCount
                while (remaining > 0L) {
                    if (isCancelled()) return TextToSpeech.STOPPED
                    val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                    val bytesRead = raf.read(buffer, 0, toRead)
                    if (bytesRead <= 0) break
                    val status = writeChunk(buffer, 0, bytesRead)
                    if (status != TextToSpeech.SUCCESS) {
                        return status
                    }
                    remaining -= bytesRead.toLong()
                }
            }
            return TextToSpeech.SUCCESS
        }

        private fun readFullyOrNull(raf: RandomAccessFile, len: Int): ByteArray? {
            val buf = ByteArray(len)
            var offset = 0
            while (offset < len) {
                val n = raf.read(buf, offset, len - offset)
                if (n < 0) return null
                offset += n
            }
            return buf
        }

        private fun matchesFourCc(buf: ByteArray, offset: Int, fourCc: String): Boolean {
            if (offset + 4 > buf.size || fourCc.length != 4) return false
            return buf[offset].toInt() == fourCc[0].code &&
                buf[offset + 1].toInt() == fourCc[1].code &&
                buf[offset + 2].toInt() == fourCc[2].code &&
                buf[offset + 3].toInt() == fourCc[3].code
        }

        private fun readLeUInt16(buf: ByteArray, offset: Int): Int {
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8)
        }

        private fun readLeUInt32(buf: ByteArray, offset: Int): Long {
            return (buf[offset].toLong() and 0xFFL) or
                ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
                ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
                ((buf[offset + 3].toLong() and 0xFFL) shl 24)
        }

        internal fun bytesPerFrame(audioFormat: Int, channelCount: Int): Int {
            val bytesPerSample = when (audioFormat) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> 2
            }
            return bytesPerSample * channelCount.coerceAtLeast(1)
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
