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

internal data class RawRangeStart(
    val arg0: Int,
    val arg1: Int,
    val arg2: Int,
)

internal class RangeStartOrderDetector(
    private val rawText: String,
) {
    private val lock = Any()
    private val buffered = mutableListOf<RawRangeStart>()

    @Volatile
    var detectedOrder: RangeStartOrder? = null
        private set

    fun onRangeStart(arg0: Int, arg1: Int, arg2: Int): List<BridgeEvent.RangeStart> =
        onRangeStartWithStatus(arg0, arg1, arg2).events

    internal data class DetectionOutcome(
        val events: List<BridgeEvent.RangeStart>,
        val buffered: Boolean,
    )

    internal fun onRangeStartWithStatus(arg0: Int, arg1: Int, arg2: Int): DetectionOutcome = synchronized(lock) {
        val textLength = rawText.length
        if (textLength <= 0) return DetectionOutcome(emptyList(), buffered = false)

        val standardValid = arg0 in 0 until arg1 && arg1 <= textLength && arg2 >= 0
        val swappedValid = arg1 in 0 until arg2 && arg2 <= textLength && arg0 >= 0

        val locked = detectedOrder
        if (locked != null) {
            val resolved = toRangeStart(arg0, arg1, arg2, locked, textLength)
            return DetectionOutcome(
                events = if (resolved != null) listOf(resolved) else emptyList(),
                buffered = false,
            )
        }

        if (!standardValid && !swappedValid) {
            return DetectionOutcome(emptyList(), buffered = false)
        }

        if (standardValid && !swappedValid) {
            detectedOrder = RangeStartOrder.STANDARD
            return DetectionOutcome(
                events = flushBufferedLocked(RangeStartOrder.STANDARD, RawRangeStart(arg0, arg1, arg2)),
                buffered = false,
            )
        }

        if (swappedValid && !standardValid) {
            detectedOrder = RangeStartOrder.AOSP_SWAPPED
            return DetectionOutcome(
                events = flushBufferedLocked(RangeStartOrder.AOSP_SWAPPED, RawRangeStart(arg0, arg1, arg2)),
                buffered = false,
            )
        }

        buffered.add(RawRangeStart(arg0, arg1, arg2))
        val inferred = inferOrderFromBufferLocked()
        if (inferred != null) {
            detectedOrder = inferred
            return DetectionOutcome(
                events = flushBufferedLocked(inferred, extra = null),
                buffered = false,
            )
        }
        if (buffered.size >= MAX_BUFFERED_AMBIGUOUS) {
            val fallback = resolveByWordBoundariesLocked()
            detectedOrder = fallback
            return DetectionOutcome(
                events = flushBufferedLocked(fallback, extra = null),
                buffered = false,
            )
        }
        DetectionOutcome(emptyList(), buffered = true)
    }

    fun flush(): List<BridgeEvent.RangeStart> = synchronized(lock) {
        if (buffered.isEmpty()) return emptyList()
        val order = detectedOrder ?: resolveByWordBoundariesLocked().also { detectedOrder = it }
        flushBufferedLocked(order, extra = null)
    }

    private fun flushBufferedLocked(
        order: RangeStartOrder,
        extra: RawRangeStart?,
    ): List<BridgeEvent.RangeStart> {
        val textLength = rawText.length
        val out = ArrayList<BridgeEvent.RangeStart>(buffered.size + if (extra != null) 1 else 0)
        for (raw in buffered) {
            toRangeStart(raw.arg0, raw.arg1, raw.arg2, order, textLength)?.let { out.add(it) }
        }
        buffered.clear()
        if (extra != null) {
            toRangeStart(extra.arg0, extra.arg1, extra.arg2, order, textLength)?.let { out.add(it) }
        }
        return out
    }

    private fun inferOrderFromBufferLocked(): RangeStartOrder? {
        if (buffered.size < 2) return null

        var allStdMonotonic = true
        var allSwapMonotonic = true
        var stdJumpProof = false
        var swapJumpProof = false

        for (i in 1 until buffered.size) {
            val prev = buffered[i - 1]
            val curr = buffered[i]

            if (curr.arg0 < prev.arg0 || curr.arg2 < prev.arg2) {
                allStdMonotonic = false
            }
            if (curr.arg1 < prev.arg1 || curr.arg0 < prev.arg0) {
                allSwapMonotonic = false
            }

            val stdFrameJump = curr.arg2 - prev.arg2
            val stdTextGap = curr.arg0 - prev.arg1
            val swapFrameJump = curr.arg0 - prev.arg0
            val swapTextGap = curr.arg1 - prev.arg2

            if (stdFrameJump >= FRAME_JUMP_DISAMBIGUATION_THRESHOLD &&
                stdTextGap in 0..MAX_ADJACENT_TEXT_GAP &&
                swapFrameJump in 0..MAX_ADJACENT_TEXT_GAP
            ) {
                stdJumpProof = true
            }
            if (swapFrameJump >= FRAME_JUMP_DISAMBIGUATION_THRESHOLD &&
                swapTextGap in 0..MAX_ADJACENT_TEXT_GAP &&
                stdFrameJump in 0..MAX_ADJACENT_TEXT_GAP
            ) {
                swapJumpProof = true
            }
        }

        if (allStdMonotonic && !allSwapMonotonic) return RangeStartOrder.STANDARD
        if (allSwapMonotonic && !allStdMonotonic) return RangeStartOrder.AOSP_SWAPPED
        if (stdJumpProof && !swapJumpProof) return RangeStartOrder.STANDARD
        if (swapJumpProof && !stdJumpProof) return RangeStartOrder.AOSP_SWAPPED
        return null
    }

    private fun resolveByWordBoundariesLocked(): RangeStartOrder {
        var stdScore = 0
        var swapScore = 0
        for (i in buffered.indices) {
            val curr = buffered[i]
            stdScore += wordBoundaryScore(curr.arg0, curr.arg1)
            swapScore += wordBoundaryScore(curr.arg1, curr.arg2)
            if (i > 0) {
                val prev = buffered[i - 1]
                stdScore += progressionScore(prev.arg0, prev.arg1, curr.arg0, curr.arg1)
                swapScore += progressionScore(prev.arg1, prev.arg2, curr.arg1, curr.arg2)
            }
        }
        return if (swapScore > stdScore) {
            RangeStartOrder.AOSP_SWAPPED
        } else {
            RangeStartOrder.STANDARD
        }
    }

    private fun wordBoundaryScore(start: Int, end: Int): Int {
        if (start !in 0 until end || end > rawText.length) return -100
        var score = 0
        val startsAtWordBoundary = start == 0 || !rawText[start - 1].isLetterOrDigit()
        val endsAtWordBoundary = end == rawText.length || !rawText[end].isLetterOrDigit()
        val startsNonWhitespace = !rawText[start].isWhitespace()
        val endsNonWhitespace = !rawText[end - 1].isWhitespace()
        if (startsAtWordBoundary && startsNonWhitespace) {
            score += 3
        } else if (startsAtWordBoundary) {
            score += 1
        }
        if (endsAtWordBoundary && endsNonWhitespace) {
            score += 3
        } else if (endsAtWordBoundary) {
            score += 1
        }
        val hasInternalWhitespace = (start until end).any { rawText[it].isWhitespace() }
        if (!hasInternalWhitespace) score += 2
        if (!startsNonWhitespace || !endsNonWhitespace) score -= 2
        return score
    }

    private fun progressionScore(
        prevStart: Int,
        prevEnd: Int,
        currStart: Int,
        currEnd: Int,
    ): Int {
        if (currStart < prevStart || currEnd < prevEnd) return -4
        if (currStart < prevEnd) return -3
        return if (currStart - prevEnd <= MAX_ADJACENT_TEXT_GAP) 2 else 0
    }

    companion object {
        private const val MAX_BUFFERED_AMBIGUOUS = 16
        private const val FRAME_JUMP_DISAMBIGUATION_THRESHOLD = 240
        private const val MAX_ADJACENT_TEXT_GAP = 32

        internal fun toRangeStart(
            arg0: Int,
            arg1: Int,
            arg2: Int,
            order: RangeStartOrder,
            textLength: Int,
        ): BridgeEvent.RangeStart? = when (order) {
            RangeStartOrder.STANDARD -> {
                if (arg0 in 0 until arg1 && arg1 <= textLength && arg2 >= 0) {
                    BridgeEvent.RangeStart(markerInFrames = arg2, start = arg0, end = arg1)
                } else {
                    null
                }
            }
            RangeStartOrder.AOSP_SWAPPED -> {
                if (arg1 in 0 until arg2 && arg2 <= textLength && arg0 >= 0) {
                    BridgeEvent.RangeStart(markerInFrames = arg0, start = arg1, end = arg2)
                } else {
                    null
                }
            }
        }
    }
}

internal class UtteranceSession(
    val rawText: String,
    val queue: LinkedBlockingQueue<BridgeEvent> = LinkedBlockingQueue(),
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val orderDetector: RangeStartOrderDetector = RangeStartOrderDetector(rawText),
) {
    private val sessionLock = Any()
    private var terminalEnqueued = false

    val textLength: Int
        get() = rawText.length

    val detectedRangeStartOrder: RangeStartOrder?
        get() = orderDetector.detectedOrder

    fun onRangeStartAndEnqueue(arg0: Int, arg1: Int, arg2: Int): RangeStartOrderDetector.DetectionOutcome {
        return synchronized(sessionLock) {
            if (cancelled.get() || terminalEnqueued) {
                return@synchronized RangeStartOrderDetector.DetectionOutcome(emptyList(), buffered = false)
            }
            val outcome = orderDetector.onRangeStartWithStatus(arg0, arg1, arg2)
            for (event in outcome.events) {
                queue.offer(event)
            }
            outcome
        }
    }

    fun flushAndEnqueueTerminal(terminalEvent: BridgeEvent) {
        synchronized(sessionLock) {
            if (!cancelled.get() && !terminalEnqueued) {
                for (event in orderDetector.flush()) {
                    queue.offer(event)
                }
            }
            terminalEnqueued = true
            queue.offer(terminalEvent)
        }
    }

    fun flushOrderDetector(): List<BridgeEvent.RangeStart> = synchronized(sessionLock) {
        orderDetector.flush()
    }
}

internal class EngineVoiceCache<V : Any>(
    private val fetchVoices: () -> Set<V>,
    private val nameOf: (V) -> String,
) {
    internal data class LookupResult<V : Any>(
        val voices: Set<V>,
        val fromCache: Boolean,
    )

    private val lock = Any()
    private var cachedVoices: Set<V>? = null
    private var voicesByName: Map<String, V>? = null
    private var generation: Long = 0L

    fun getVoices(forceRefresh: Boolean = false): Set<V> = getVoicesWithHit(forceRefresh).voices

    fun getVoicesWithHit(forceRefresh: Boolean = false): LookupResult<V> {
        val startGen = synchronized(lock) {
            val cached = cachedVoices
            if (!forceRefresh && cached != null) {
                return LookupResult(cached, fromCache = true)
            }
            generation
        }

        val fresh = runCatching { fetchVoices() }.getOrNull()
            ?: return LookupResult(emptySet(), fromCache = false)

        synchronized(lock) {
            if (generation == startGen) {
                cachedVoices = fresh
                voicesByName = fresh.associateBy(nameOf)
            }
        }
        return LookupResult(fresh, fromCache = false)
    }

    fun findVoice(voiceName: String): V? {
        val cached = synchronized(lock) {
            voicesByName?.get(voiceName)
        }
        if (cached != null) return cached
        val refreshed = getVoices(forceRefresh = true)
        return synchronized(lock) {
            voicesByName?.get(voiceName) ?: refreshed.firstOrNull { nameOf(it) == voiceName }
        }
    }

    fun clear() {
        synchronized(lock) {
            generation++
            cachedVoices = null
            voicesByName = null
        }
    }
}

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
    private val rmsThreshold: Double = DEFAULT_RMS_THRESHOLD,
) {
    private data class PendingBucket(
        val bucketFrame: Long,
        val events: MutableList<BridgeEvent.RangeStart> = mutableListOf(),
    )

    val isEnabled: Boolean = isStarVoice(voiceName)
    private var sampleRateHz: Int = initialSampleRateHz.coerceAtLeast(1)
    var streamedFrames: Long = 0L
        private set
    var firstActiveFrame: Long? = null
        private set

    private var windowStartFrame: Long = 0L
    private var windowFrameCount: Int = 0
    private var windowSumSq: Double = 0.0

    private val onsetBuffer = mutableListOf<BridgeEvent.RangeStart>()
    private var currentBucket: PendingBucket? = null
    private var prevBucketEnd: Long? = null
    private var lastEmittedFrame: Long? = null

    val stepFrames: Int
        get() = (sampleRateHz / 5).coerceAtLeast(1)

    val rmsWindowFrames: Int
        get() = (sampleRateHz / 100).coerceAtLeast(1)

    val maxOnsetBufferFrames: Long
        get() = maxOf(stepFrames.toLong() * 2L, (sampleRateHz / 2).toLong())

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
            scanRmsOnset(
                buffer = buffer,
                offset = offset,
                frameCount = frameCount,
                audioFormat = audioFormat,
                channels = channels,
            )
        }
        streamedFrames += frameCount.toLong()
    }

    fun shouldBufferForOnset(): Boolean =
        isEnabled && firstActiveFrame == null && streamedFrames < maxOnsetBufferFrames

    fun isGridMarker(markerInFrames: Int): Boolean {
        if (markerInFrames < 0) return false
        val step = stepFrames.toLong()
        val marker = markerInFrames.toLong()
        if (marker < step - QUANTIZATION_TOLERANCE_FRAMES) return false
        val nearestMultiple = bucketFrameFor(marker, step)
        return kotlin.math.abs(marker - nearestMultiple) <= QUANTIZATION_TOLERANCE_FRAMES
    }

    fun submitRangeStart(event: BridgeEvent.RangeStart): List<BridgeEvent.RangeStart> {
        if (!isEnabled) return listOf(event)

        if (shouldBufferForOnset()) {
            if (!isGridMarker(event.markerInFrames) && onsetBuffer.isEmpty() && currentBucket == null) {
                lastEmittedFrame = maxOf(lastEmittedFrame ?: 0L, event.markerInFrames.toLong())
                return listOf(event)
            }
            onsetBuffer.add(event)
            return emptyList()
        }

        val out = mutableListOf<BridgeEvent.RangeStart>()
        if (onsetBuffer.isNotEmpty()) {
            for (buffered in onsetBuffer) {
                processAfterOnset(buffered, out)
            }
            onsetBuffer.clear()
        }
        processAfterOnset(event, out)
        return out
    }

    fun drainReady(): List<BridgeEvent.RangeStart> {
        if (!isEnabled || shouldBufferForOnset() || onsetBuffer.isEmpty()) return emptyList()
        val out = mutableListOf<BridgeEvent.RangeStart>()
        for (buffered in onsetBuffer) {
            processAfterOnset(buffered, out)
        }
        onsetBuffer.clear()
        return out
    }

    fun flush(): List<BridgeEvent.RangeStart> {
        if (!isEnabled) return emptyList()
        val out = mutableListOf<BridgeEvent.RangeStart>()
        if (onsetBuffer.isNotEmpty()) {
            for (buffered in onsetBuffer) {
                processAfterOnset(buffered, out)
            }
            onsetBuffer.clear()
        }
        currentBucket?.let { bucket ->
            emitBucket(bucket, out)
            currentBucket = null
        }
        return out
    }

    private fun processAfterOnset(
        event: BridgeEvent.RangeStart,
        out: MutableList<BridgeEvent.RangeStart>,
    ) {
        if (!isGridMarker(event.markerInFrames)) {
            currentBucket?.let { bucket ->
                emitBucket(bucket, out)
                currentBucket = null
            }
            val marker = event.markerInFrames.toLong()
            val floor = lastEmittedFrame
            val emitted = if (floor != null && prevBucketEnd != null && marker <= floor) {
                floor + 1L
            } else {
                marker
            }
            lastEmittedFrame = maxOf(floor ?: 0L, emitted)
            val clampedInt = emitted.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            out.add(if (clampedInt == event.markerInFrames) event else event.copy(markerInFrames = clampedInt))
            return
        }

        val step = stepFrames.toLong()
        val bucketFrame = bucketFrameFor(event.markerInFrames.toLong(), step)
        val existing = currentBucket
        when {
            existing == null -> {
                currentBucket = PendingBucket(bucketFrame = bucketFrame, events = mutableListOf(event))
            }
            bucketFrame == existing.bucketFrame -> {
                existing.events.add(event)
            }
            bucketFrame > existing.bucketFrame -> {
                emitBucket(existing, out)
                currentBucket = PendingBucket(bucketFrame = bucketFrame, events = mutableListOf(event))
            }
            else -> {
                existing.events.add(event)
            }
        }
    }

    private fun emitBucket(
        bucket: PendingBucket,
        out: MutableList<BridgeEvent.RangeStart>,
    ) {
        val events = bucket.events
        val n = events.size
        if (n == 0) return

        val step = stepFrames.toLong()
        val bucketEnd = bucket.bucketFrame
        val rawBucketStart = if (prevBucketEnd == null) {
            val bucketFloor = (bucketEnd - step).coerceAtLeast(0L)
            val baseStart = firstActiveFrame?.coerceAtLeast(bucketFloor) ?: (bucketEnd - step / 2L).coerceAtLeast(0L)
            val maxStart = (bucketEnd - n.toLong()).coerceAtLeast(0L)
            baseStart.coerceIn(0L, maxStart)
        } else {
            maxOf(prevBucketEnd!!, bucketEnd - step)
        }

        val floor = lastEmittedFrame?.let { it + 1L } ?: 0L
        val bucketStart = if (floor < bucketEnd) {
            val maxStart = (bucketEnd - n.toLong()).coerceAtLeast(floor)
            maxOf(rawBucketStart, floor).coerceAtMost(maxStart)
        } else {
            floor
        }

        val span = (bucketEnd - bucketStart).coerceAtLeast(0L)
        var totalWeight = 0L
        val weights = LongArray(n)
        for (i in 0 until n) {
            val w = (events[i].end - events[i].start).coerceAtLeast(1).toLong()
            weights[i] = w
            totalWeight += w
        }
        val safeTotalWeight = totalWeight.coerceAtLeast(1L)

        var cumWeight = 0L
        var prevWordFrame: Long? = null
        for (i in 0 until n) {
            val rawFrame = bucketStart + (cumWeight * span) / safeTotalWeight
            val minAllowed = prevWordFrame?.let { it + 1L } ?: bucketStart
            val maxAllowed = bucketEnd - (n - i).toLong()
            val frame = if (minAllowed <= maxAllowed) {
                rawFrame.coerceIn(minAllowed, maxAllowed)
            } else {
                minAllowed
            }
            val frameInt = frame.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val ev = events[i]
            out.add(if (frameInt == ev.markerInFrames) ev else ev.copy(markerInFrames = frameInt))
            prevWordFrame = frame
            cumWeight += weights[i]
        }

        prevBucketEnd = maxOf(prevBucketEnd ?: 0L, bucketEnd)
        lastEmittedFrame = prevWordFrame
    }

    private fun scanRmsOnset(
        buffer: ByteArray,
        offset: Int,
        frameCount: Int,
        audioFormat: Int,
        channels: Int,
    ) {
        val windowFrames = rmsWindowFrames
        for (f in 0 until frameCount) {
            val framePeakSq = maxNormalizedSampleSquare(
                buffer = buffer,
                offset = offset,
                frameIndex = f,
                audioFormat = audioFormat,
                channels = channels,
            )
            windowSumSq += framePeakSq
            windowFrameCount++
            if (windowFrameCount >= windowFrames) {
                val rms = kotlin.math.sqrt(windowSumSq / windowFrameCount.toDouble())
                if (rms > rmsThreshold) {
                    firstActiveFrame = windowStartFrame
                    return
                }
                windowStartFrame += windowFrameCount.toLong()
                windowFrameCount = 0
                windowSumSq = 0.0
            }
        }
    }

    companion object {
        const val DEFAULT_RMS_THRESHOLD = 0.00398
        private const val QUANTIZATION_TOLERANCE_FRAMES = 2L

        fun isStarVoice(voiceName: String?): Boolean {
            if (voiceName.isNullOrBlank()) return false
            return voiceName.contains("-star", ignoreCase = true) ||
                MlKitVoiceRepository.extractStarToken(voiceName) != null
        }

        private fun bucketFrameFor(marker: Long, step: Long): Long =
            ((marker + step / 2L) / step) * step

        private fun maxNormalizedSampleSquare(
            buffer: ByteArray,
            offset: Int,
            frameIndex: Int,
            audioFormat: Int,
            channels: Int,
        ): Double {
            var maxSq = 0.0
            when (audioFormat) {
                AudioFormat.ENCODING_PCM_8BIT -> {
                    val frameOffset = offset + frameIndex * channels
                    for (ch in 0 until channels) {
                        val unsignedSample = buffer[frameOffset + ch].toInt() and 0xFF
                        val norm = (unsignedSample - 128) / 128.0
                        val sq = norm * norm
                        if (sq > maxSq) maxSq = sq
                    }
                }
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val bytesPerSample = 4
                    val bpf = bytesPerSample * channels
                    val frameOffset = offset + frameIndex * bpf
                    for (ch in 0 until channels) {
                        val sOff = frameOffset + ch * bytesPerSample
                        val bits = (buffer[sOff].toInt() and 0xFF) or
                            ((buffer[sOff + 1].toInt() and 0xFF) shl 8) or
                            ((buffer[sOff + 2].toInt() and 0xFF) shl 16) or
                            ((buffer[sOff + 3].toInt() and 0xFF) shl 24)
                        val sample = Float.fromBits(bits)
                        if (sample.isFinite()) {
                            val norm = sample.toDouble()
                            val sq = norm * norm
                            if (sq > maxSq) maxSq = sq
                        }
                    }
                }
                else -> {
                    val bytesPerSample = 2
                    val bpf = bytesPerSample * channels
                    val frameOffset = offset + frameIndex * bpf
                    for (ch in 0 until channels) {
                        val sOff = frameOffset + ch * bytesPerSample
                        val lo = buffer[sOff].toInt() and 0xFF
                        val hi = buffer[sOff + 1].toInt()
                        val sample = (hi shl 8) or lo
                        val norm = sample / 32_768.0
                        val sq = norm * norm
                        if (sq > maxSq) maxSq = sq
                    }
                }
            }
            return maxSq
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
    private var activeHandle: AndroidBridgeTtsHandle? = null
    @Volatile
    private var initialized = false
    @Volatile
    private var shutdownFlag = false

    private val activeUtterances = ConcurrentHashMap<String, UtteranceSession>()
    private val stopGeneration = AtomicLong(0L)

    private class AndroidBridgeTtsHandle(
        val engine: TextToSpeech,
    ) : BridgeTtsHandle {
        val voiceCache = EngineVoiceCache<Voice>(
            fetchVoices = { engine.voices.orEmpty() },
            nameOf = { it.name },
        )

        fun clearVoiceCache() {
            voiceCache.clear()
        }

        override fun bindVoice(voiceName: String): Boolean {
            val voice = voiceCache.findVoice(voiceName) ?: return false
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
            val outcome = session.onRangeStartAndEnqueue(start, end, frame)
            if (outcome.events.isEmpty()) {
                if (outcome.buffered) {
                    bridgeLog {
                        Log.d(
                            TAG,
                            "onRangeStart id=$utteranceId raw=($start,$end,$frame) -> buffered pending order",
                        )
                    }
                }
                return
            }
            for (event in outcome.events) {
                bridgeLog {
                    Log.d(
                        TAG,
                        "onRangeStart id=$utteranceId raw=($start,$end,$frame) -> " +
                            "marker=${event.markerInFrames} span=${event.start}..${event.end}",
                    )
                }
            }
        }

        override fun onDone(utteranceId: String) {
            bridgeLog { Log.d(TAG, "onDone id=$utteranceId") }
            val session = activeUtterances[utteranceId] ?: return
            session.flushAndEnqueueTerminal(BridgeEvent.Done)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String) {
            bridgeWarn("onError(legacy) id=$utteranceId")
            val session = activeUtterances[utteranceId] ?: return
            session.flushAndEnqueueTerminal(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))
        }

        override fun onError(utteranceId: String, errorCode: Int) {
            bridgeWarn("onError id=$utteranceId code=$errorCode")
            val session = activeUtterances[utteranceId] ?: return
            session.flushAndEnqueueTerminal(BridgeEvent.Error(errorCode))
        }

        override fun onStop(utteranceId: String, interrupted: Boolean) {
            bridgeWarn("onStop id=$utteranceId interrupted=$interrupted")
            val session = activeUtterances[utteranceId] ?: return
            session.flushAndEnqueueTerminal(BridgeEvent.Stopped)
        }
    }

    private fun ensureTtsHandle(): AndroidBridgeTtsHandle? = synchronized(initLock) {
        if (shutdownFlag) return null
        activeHandle?.takeIf { initialized }?.let { return it }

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
        val handle = AndroidBridgeTtsHandle(created)
        activeHandle = handle
        initialized = true
        bridgeLog { Log.i(TAG, "ensureTts initialized in ${System.currentTimeMillis() - startMs}ms") }
        return handle
    }

    private fun invalidateTts(deadEngine: TextToSpeech?) {
        synchronized(initLock) {
            val current = activeHandle
            if (deadEngine == null || current?.engine === deadEngine) {
                activeHandle = null
                initialized = false
                current?.clearVoiceCache()
                runCatching { current?.engine?.shutdown() }.let { }
                bridgeWarn("Invalidated Google TextToSpeech client")
            }
        }
    }

    fun queryGoogleVoices(): List<GoogleVoiceCandidate> {
        val handle = ensureTtsHandle() ?: return emptyList()
        return runCatching {
            handle.voiceCache.getVoices(forceRefresh = true).map { it.toCandidate() }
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

        var handle = ensureTtsHandle()
        if (handle == null) {
            finishError(TextToSpeech.ERROR_SERVICE)
            return
        }

        if (handle.voiceCache.getVoices(forceRefresh = false).isEmpty()) {
            bridgeWarn("Google TTS returned 0 voices; rebinding client once")
            invalidateTts(handle.engine)
            handle = ensureTtsHandle()
            if (handle == null) {
                finishError(TextToSpeech.ERROR_SERVICE)
                return
            }
        }

        val matchedVoice = resolveVoiceWithCache(
            cache = handle.voiceCache,
            toCandidate = { it.toCandidate() },
            requestedVoiceName = requestedVoiceName,
            targetLocale = targetLocale,
            allowFallback = allowFallback,
        )
        if (matchedVoice == null) {
            bridgeWarn("No matching Google voice for req=$requestedVoiceName locale=$targetLocale")
            finishError(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            return
        }

        var voiceStatus = runCatching { handle.engine.setVoice(matchedVoice) }.getOrDefault(TextToSpeech.ERROR)
        if (voiceStatus != TextToSpeech.SUCCESS) {
            bridgeWarn("setVoice(${matchedVoice.name}) failed (status=$voiceStatus); rebinding Google TTS client")
            invalidateTts(handle.engine)
            handle = ensureTtsHandle()
            val reboundVoice = handle?.voiceCache?.findVoice(matchedVoice.name)
            if (handle == null || reboundVoice == null) {
                finishError(TextToSpeech.ERROR_SYNTHESIS)
                return
            }
            voiceStatus = runCatching { handle.engine.setVoice(reboundVoice) }.getOrDefault(TextToSpeech.ERROR)
            if (voiceStatus != TextToSpeech.SUCCESS) {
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
            initialHandle = handle,
            initialVoiceBound = true,
            activeUtterances = activeUtterances,
            ensureHandle = { ensureTtsHandle() },
            invalidateHandle = { dead ->
                invalidateTts((dead as? AndroidBridgeTtsHandle)?.engine)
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
        runCatching { activeHandle?.engine?.stop() }.let { }
    }

    fun shutdown() {
        shutdownFlag = true
        stop()
        synchronized(initLock) {
            val existing = activeHandle
            activeHandle = null
            initialized = false
            existing?.clearVoiceCache()
            runCatching { existing?.engine?.shutdown() }.let { }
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

        private fun Voice.toCandidate(): GoogleVoiceCandidate = GoogleVoiceCandidate(
            name = name,
            locale = locale,
            isNetworkConnectionRequired = isNetworkConnectionRequired,
            features = features ?: emptySet(),
        )

        private inline fun bridgeLog(block: () -> Unit) {
            runCatching { block() }.let { }
        }

        private fun bridgeWarn(message: String) {
            runCatching { Log.w(TAG, message) }.let { }
        }

        internal fun matchesRequestedVoice(candidateName: String, requestedName: String): Boolean {
            val cleanTarget = requestedName.trim()
            if (cleanTarget.isEmpty()) return true
            if (candidateName.equals(cleanTarget, ignoreCase = true) ||
                candidateName.removeSuffix("-local").equals(cleanTarget.removeSuffix("-local"), ignoreCase = true)
            ) {
                return true
            }
            val targetStar = MlKitVoiceRepository.extractStarToken(cleanTarget)
            return targetStar != null && MlKitVoiceRepository.extractStarToken(candidateName) == targetStar
        }

        internal fun <V : Any> resolveVoiceWithCache(
            cache: EngineVoiceCache<V>,
            toCandidate: (V) -> GoogleVoiceCandidate,
            requestedVoiceName: String?,
            targetLocale: Locale,
            allowFallback: Boolean,
        ): V? {
            val initial = cache.getVoicesWithHit(forceRefresh = false)
            var usedCache = initial.fromCache
            var rawVoices = initial.voices
            if (rawVoices.isEmpty() && usedCache) {
                usedCache = false
                rawVoices = cache.getVoices(forceRefresh = true)
            }
            if (rawVoices.isEmpty()) return null

            fun pick(voices: Set<V>): V? {
                val candidates = voices.map(toCandidate)
                val matched = matchGoogleVoice(
                    candidates = candidates,
                    targetVoiceName = requestedVoiceName,
                    targetLocale = targetLocale,
                    allowFallback = allowFallback,
                ) ?: return null
                return voices.firstOrNull { toCandidate(it).name == matched.name }
            }

            var matched = pick(rawVoices)
            val cleanTarget = requestedVoiceName?.trim()?.takeIf { it.isNotEmpty() }
            if (usedCache &&
                (matched == null || (cleanTarget != null && !matchesRequestedVoice(toCandidate(matched).name, cleanTarget)))
            ) {
                val refreshed = cache.getVoices(forceRefresh = true)
                if (refreshed.isNotEmpty()) {
                    matched = pick(refreshed) ?: matched
                }
            }
            return matched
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
                val session = UtteranceSession(rawText = rawText)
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
                        flushOrderDetector = { session.flushOrderDetector() },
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
            flushOrderDetector: () -> List<BridgeEvent.RangeStart> = { emptyList() },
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
            val pendingPreStartEvents = mutableListOf<BridgeEvent.RangeStart>()
            val frameAligner = PcmFrameAligner(
                bytesPerFrame(currentAudioFormat, currentChannelCount),
            )
            val starRangeAdjuster = StarRangeAdjuster(
                voiceName = voiceName,
                initialSampleRateHz = currentSampleRateHz,
            )

            fun emitAdjusted(events: List<BridgeEvent.RangeStart>) {
                if (events.isEmpty() || terminalCalled.get() || sink.hasFinished()) return
                for (range in events) {
                    sink.rangeStart(range.markerInFrames, range.start, range.end)
                }
            }

            fun submitRangeEvent(event: BridgeEvent.RangeStart) {
                if (terminalCalled.get() || sink.hasFinished()) return
                if (!started) {
                    pendingPreStartEvents += event
                    return
                }
                emitAdjusted(starRangeAdjuster.submitRangeStart(event))
            }

            fun flushPreStartEvents() {
                if (!started || pendingPreStartEvents.isEmpty()) return
                val snapshot = pendingPreStartEvents.toList()
                pendingPreStartEvents.clear()
                for (event in snapshot) {
                    emitAdjusted(starRangeAdjuster.submitRangeStart(event))
                }
            }

            fun flushAllRangeStarts() {
                if (!started) return
                flushPreStartEvents()
                for (event in flushOrderDetector()) {
                    submitRangeEvent(event)
                }
                emitAdjusted(starRangeAdjuster.flush())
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
                    flushPreStartEvents()
                    return true
                }
                val rc = sink.start(sampleRateHz, audioFormat, channelCount)
                started = true
                if (rc != TextToSpeech.SUCCESS) {
                    pendingPreStartEvents.clear()
                    onCancelEngine()
                    finishDone()
                    return false
                }
                flushPreStartEvents()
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
                            emitAdjusted(starRangeAdjuster.drainReady())
                        }
                        rc
                    },
                )
            }.getOrDefault(TextToSpeech.ERROR)

            while (true) {
                if (isCancelled()) {
                    if (started) {
                        flushAllRangeStarts()
                    } else {
                        pendingPreStartEvents.clear()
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
                            flushAllRangeStarts()
                            finishDone()
                            break
                        }
                    }
                    pendingPreStartEvents.clear()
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
                            emitAdjusted(starRangeAdjuster.drainReady())
                        } else {
                            pendingPreStartEvents.clear()
                            onCancelEngine()
                            finishDone()
                            break
                        }
                    }
                    is BridgeEvent.RangeStart -> {
                        submitRangeEvent(event)
                    }
                    is BridgeEvent.Done -> {
                        val wavInfo = tempFile?.let { runCatching { parseWavInfo(it) }.getOrNull() }
                        if (wavInfo != null && wavInfo.dataSize > streamedPcmBytes) {
                            if (!ensureStarted(wavInfo.sampleRateHz, wavInfo.audioFormat, wavInfo.channelCount)) {
                                break
                            }
                            val tailResult = streamWavTail(tempFile, wavInfo)
                            if (tailResult != TextToSpeech.SUCCESS) {
                                pendingPreStartEvents.clear()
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
                        flushAllRangeStarts()
                        finishDone()
                        break
                    }
                    is BridgeEvent.Error -> {
                        if (!started && !sink.hasStarted() && onBeforePreStartError?.invoke(event.errorCode) == true) {
                            pendingPreStartEvents.clear()
                            break
                        }
                        if (started) {
                            flushAllRangeStarts()
                        } else {
                            pendingPreStartEvents.clear()
                        }
                        finishError(event.errorCode)
                        break
                    }
                    is BridgeEvent.Stopped -> {
                        if (started) {
                            flushAllRangeStarts()
                        } else {
                            pendingPreStartEvents.clear()
                        }
                        finishDone()
                        break
                    }
                }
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
