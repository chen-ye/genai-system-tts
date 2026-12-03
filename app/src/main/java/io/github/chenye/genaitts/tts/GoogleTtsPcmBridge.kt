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

internal data class UtteranceSession(
    val textLength: Int,
    val queue: LinkedBlockingQueue<BridgeEvent> = LinkedBlockingQueue(),
    val cancelled: AtomicBoolean = AtomicBoolean(false),
)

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
                textLength = session.textLength,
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
        sink: SynthesisSink,
    ) {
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
        val session = UtteranceSession(textLength = rawText.length)
        activeUtterances[utteranceId] = session

        try {
            bridgeLog {
                Log.i(TAG, "synthesizeToFile start id=$utteranceId voice=${matchedVoice.name} len=${rawText.length}")
            }
            var enqueueStatus = runCatching {
                engine.synthesizeToFile(rawText, params, tempFile, utteranceId)
            }.getOrDefault(TextToSpeech.ERROR)
            if (enqueueStatus != TextToSpeech.SUCCESS) {
                bridgeWarn("synthesizeToFile returned $enqueueStatus for id=$utteranceId; rebinding once")
                invalidateTts(engine)
                engine = ensureTts()
                val reboundVoice = engine?.let { rebound ->
                    runCatching { rebound.voices.orEmpty().firstOrNull { it.name == matchedVoice.name } }.getOrNull()
                }
                if (engine != null && reboundVoice != null &&
                    runCatching { engine.setVoice(reboundVoice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
                ) {
                    engine.setSpeechRate(normalizedRate)
                    engine.setPitch(normalizedPitch)
                    enqueueStatus = runCatching {
                        engine.synthesizeToFile(rawText, params, tempFile, utteranceId)
                    }.getOrDefault(TextToSpeech.ERROR)
                }
            }
            if (enqueueStatus != TextToSpeech.SUCCESS) {
                bridgeWarn("synthesizeToFile failed id=$utteranceId status=$enqueueStatus")
                finishError(TextToSpeech.ERROR_SYNTHESIS)
                return
            }

            val activeEngine = engine
            val started = sink.hasStarted()
            driveSynthesisEvents(
                queue = session.queue,
                sink = sink,
                initialStarted = started,
                tempFile = tempFile,
                isCancelled = { session.cancelled.get() },
                onCancelEngine = {
                    session.cancelled.set(true)
                    runCatching { activeEngine?.stop() }.let { }
                },
                onTimeout = {
                    bridgeWarn(
                        "Synthesis poll timeout id=$utteranceId voice=${matchedVoice.name} " +
                            "len=${rawText.length} fileLen=${tempFile.length()}",
                    )
                    invalidateTts(activeEngine)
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

        private inline fun bridgeLog(block: () -> Unit) {
            runCatching { block() }.let { }
        }

        private fun bridgeWarn(message: String) {
            runCatching { Log.w(TAG, message) }.let { }
        }

        internal fun driveSynthesisEvents(
            queue: LinkedBlockingQueue<BridgeEvent>,
            sink: SynthesisSink,
            initialStarted: Boolean = sink.hasStarted(),
            tempFile: File? = null,
            isCancelled: () -> Boolean,
            onCancelEngine: () -> Unit,
            onTimeout: () -> Unit = {},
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
            val pendingRangeStarts = mutableListOf<BridgeEvent.RangeStart>()

            fun flushPendingRangeStarts() {
                if (!started || pendingRangeStarts.isEmpty()) return
                if (!terminalCalled.get() && !sink.hasFinished()) {
                    for (range in pendingRangeStarts) {
                        sink.rangeStart(range.markerInFrames, range.start, range.end)
                    }
                }
                pendingRangeStarts.clear()
            }

            fun ensureStarted(sampleRateHz: Int, audioFormat: Int, channelCount: Int): Boolean {
                if (started) return true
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

            while (true) {
                if (isCancelled()) {
                    pendingRangeStarts.clear()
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
                        val tailResult = runCatching {
                            streamFileTailToCallback(
                                file = tempFile,
                                startOffset = wavInfo.dataOffset + streamedPcmBytes,
                                byteCount = wavInfo.dataSize - streamedPcmBytes,
                                maxBufferSize = sink.maxBufferSize,
                                isCancelled = isCancelled,
                                writeChunk = { buf, offset, len ->
                                    val rc = sink.audioAvailable(buf, offset, len)
                                    if (rc == TextToSpeech.SUCCESS) {
                                        streamedPcmBytes += len.toLong()
                                    }
                                    rc
                                },
                            )
                        }.getOrDefault(TextToSpeech.ERROR)
                        if (tailResult == TextToSpeech.SUCCESS) {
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
                                DEFAULT_SAMPLE_RATE_HZ,
                                AudioFormat.ENCODING_PCM_16BIT,
                                DEFAULT_CHANNEL_COUNT,
                            )
                        ) {
                            break
                        }
                        val chunkResult = streamPcmToCallback(
                            audio = event.audio,
                            maxBufferSize = sink.maxBufferSize,
                            isCancelled = isCancelled,
                            writeChunk = { buf, offset, len ->
                                val rc = sink.audioAvailable(buf, offset, len)
                                if (rc == TextToSpeech.SUCCESS) {
                                    streamedPcmBytes += len.toLong()
                                }
                                rc
                            },
                        )
                        if (chunkResult != TextToSpeech.SUCCESS) {
                            pendingRangeStarts.clear()
                            onCancelEngine()
                            finishDone()
                            break
                        }
                    }
                    is BridgeEvent.RangeStart -> {
                        if (!terminalCalled.get() && !sink.hasFinished()) {
                            if (started) {
                                sink.rangeStart(event.markerInFrames, event.start, event.end)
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
                            val tailResult = runCatching {
                                streamFileTailToCallback(
                                    file = tempFile,
                                    startOffset = wavInfo.dataOffset + streamedPcmBytes,
                                    byteCount = wavInfo.dataSize - streamedPcmBytes,
                                    maxBufferSize = sink.maxBufferSize,
                                    isCancelled = isCancelled,
                                    writeChunk = { buf, offset, len ->
                                        val rc = sink.audioAvailable(buf, offset, len)
                                        if (rc == TextToSpeech.SUCCESS) {
                                            streamedPcmBytes += len.toLong()
                                        }
                                        rc
                                    },
                                )
                            }.getOrDefault(TextToSpeech.ERROR)
                            if (tailResult != TextToSpeech.SUCCESS) {
                                pendingRangeStarts.clear()
                                onCancelEngine()
                                finishDone()
                                break
                            }
                        }
                        if (!ensureStarted(
                                wavInfo?.sampleRateHz ?: DEFAULT_SAMPLE_RATE_HZ,
                                wavInfo?.audioFormat ?: AudioFormat.ENCODING_PCM_16BIT,
                                wavInfo?.channelCount ?: DEFAULT_CHANNEL_COUNT,
                            )
                        ) {
                            break
                        }
                        finishDone()
                        break
                    }
                    is BridgeEvent.Error -> {
                        pendingRangeStarts.clear()
                        finishError(event.errorCode)
                        break
                    }
                    is BridgeEvent.Stopped -> {
                        pendingRangeStarts.clear()
                        finishDone()
                        break
                    }
                }
            }
        }

        internal fun normalizeRangeStart(
            textLength: Int,
            start: Int,
            end: Int,
            frame: Int,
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
                    val standardWordLen = end - start
                    val swappedWordLen = frame - end
                    if (swappedWordLen > standardWordLen * 8 && frame > 200) {
                        BridgeEvent.RangeStart(
                            markerInFrames = frame,
                            start = start,
                            end = end,
                        )
                    } else {
                        BridgeEvent.RangeStart(
                            markerInFrames = start,
                            start = end,
                            end = frame,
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
