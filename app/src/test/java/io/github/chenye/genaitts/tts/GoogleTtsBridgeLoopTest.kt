package io.github.chenye.genaitts.tts

import android.media.AudioFormat
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GoogleTtsBridgeLoopTest {
    private class RecordingSink(
        override val maxBufferSize: Int = 4,
        private val audioReturnCode: Int = TextToSpeech.SUCCESS,
    ) : SynthesisSink {
        var startCount = 0
        var lastSampleRate = 0
        var lastFormat = 0
        var lastChannels = 0
        val chunks = mutableListOf<ByteArray>()
        val rangeStarts = mutableListOf<Triple<Int, Int, Int>>()
        val callOrder = mutableListOf<String>()
        var doneCount = 0
        val errors = mutableListOf<Int>()

        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
            startCount++
            lastSampleRate = sampleRateInHz
            lastFormat = audioFormat
            lastChannels = channelCount
            callOrder += "start"
            return TextToSpeech.SUCCESS
        }

        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
            chunks += buffer.copyOfRange(offset, offset + length)
            callOrder += "audio:${length}"
            return audioReturnCode
        }

        override fun rangeStart(markerInFrames: Int, start: Int, end: Int) {
            rangeStarts += Triple(markerInFrames, start, end)
            callOrder += "range:$markerInFrames:$start:$end"
        }

        override fun done(): Int {
            doneCount++
            callOrder += "done"
            return TextToSpeech.SUCCESS
        }

        override fun error(errorCode: Int) {
            errors += errorCode
            callOrder += "error:$errorCode"
        }

        override fun hasStarted(): Boolean = startCount > 0

        override fun hasFinished(): Boolean = doneCount > 0 || errors.isNotEmpty()
    }

    @Test
    fun `streams BeginSynthesis, chunked audio, and calls done once`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.AudioChunk(byteArrayOf(1, 2, 3, 4, 5, 6)))
        queue.offer(BridgeEvent.Done)
        // Extra trailing events must not trigger double done/error
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 4)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(1, sink.startCount)
        assertEquals(24_000, sink.lastSampleRate)
        assertEquals(2, sink.chunks.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), sink.chunks[0])
        assertArrayEquals(byteArrayOf(5, 6), sink.chunks[1])
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
    }

    @Test
    fun `error event calls error once and never calls done`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))

        val sink = RecordingSink()
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(0, sink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), sink.errors)
    }

    @Test
    fun `stopped event calls done cleanly without error`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.Stopped)

        val sink = RecordingSink()
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
    }

    @Test
    fun `done without BeginSynthesis calls start then done`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink()
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(1, sink.startCount)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
    }

    @Test
    fun `partial onAudioAvailable plus full tempFile streams missing tail before done`() {
        val fullPcm = ByteArray(16) { (it + 1).toByte() }
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
        )
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            queue.offer(BridgeEvent.AudioChunk(fullPcm.copyOfRange(0, 6)))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 4)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(1, sink.startCount)
            assertEquals(1, sink.doneCount)
            assertEquals(0, sink.errors.size)
            val collected = sink.chunks.flatMap { it.toList() }.toByteArray()
            assertArrayEquals(fullPcm, collected)
            assertEquals(true, sink.chunks.all { it.size <= 4 && it.size % 2 == 0 })
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `zero onAudioAvailable plus valid non-44-byte WAV tempFile starts from fmt and streams full PCM`() {
        val fullPcm = ByteArray(12) { (it + 10).toByte() }
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 22_050,
            channels = 2,
            bitsPerSample = 16,
            extraJunkBeforeFmt = byteArrayOf(1, 2, 3, 4, 5), // odd length -> tests RIFF pad byte
            extraListBeforeData = byteArrayOf(9, 8, 7, 6),
        )
        try {
            val parsed = GoogleTtsPcmBridge.parseWavInfo(wavFile)
            assertNotNull(parsed)
            assertEquals(22_050, parsed!!.sampleRateHz)
            assertEquals(AudioFormat.ENCODING_PCM_16BIT, parsed.audioFormat)
            assertEquals(2, parsed.channelCount)
            assertEquals(fullPcm.size.toLong(), parsed.dataSize)

            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 4)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(1, sink.startCount)
            assertEquals(22_050, sink.lastSampleRate)
            assertEquals(AudioFormat.ENCODING_PCM_16BIT, sink.lastFormat)
            assertEquals(2, sink.lastChannels)
            assertEquals(1, sink.doneCount)
            assertEquals(0, sink.errors.size)
            val collected = sink.chunks.flatMap { it.toList() }.toByteArray()
            assertArrayEquals(fullPcm, collected)
            assertEquals(true, sink.chunks.all { it.size <= 4 && it.size % 4 == 0 })
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `odd-byte AudioChunk carries trailing byte across chunks and tempFile tail without duplication`() {
        val fullPcm = ByteArray(16) { (it + 40).toByte() }
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
        )
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            // 3 bytes + 2 bytes = 5 bytes streamed (1 byte carried into tempFile tail of 11 bytes!)
            queue.offer(BridgeEvent.AudioChunk(fullPcm.copyOfRange(0, 3)))
            queue.offer(BridgeEvent.AudioChunk(fullPcm.copyOfRange(3, 5)))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 4)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(1, sink.doneCount)
            assertEquals(true, sink.chunks.all { it.size % 2 == 0 })
            val collected = sink.chunks.flatMap { it.toList() }.toByteArray()
            assertArrayEquals(fullPcm, collected)
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `full onAudioAvailable already streamed sends no duplicate bytes`() {
        val fullPcm = ByteArray(10) { (it + 20).toByte() }
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
        )
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            queue.offer(BridgeEvent.AudioChunk(fullPcm))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 4)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(1, sink.startCount)
            assertEquals(1, sink.doneCount)
            assertEquals(0, sink.errors.size)
            val collected = sink.chunks.flatMap { it.toList() }.toByteArray()
            assertArrayEquals(fullPcm, collected)
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `poll timeout recovers complete WAV from tempFile when onDone is dropped`() {
        val fullPcm = ByteArray(12) { (it + 30).toByte() }
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
        )
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            queue.offer(BridgeEvent.AudioChunk(fullPcm.copyOfRange(0, 4)))
            // Simulate dropped onDone -> queue.poll times out

            var timeoutCalled = 0
            val sink = RecordingSink(maxBufferSize = 4)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                isCancelled = { false },
                onCancelEngine = {},
                onTimeout = { timeoutCalled++ },
                pollTimeoutMs = 20L,
            )

            assertEquals(1, timeoutCalled)
            assertEquals(1, sink.startCount)
            assertEquals(1, sink.doneCount)
            assertEquals(0, sink.errors.size)
            val collected = sink.chunks.flatMap { it.toList() }.toByteArray()
            assertArrayEquals(fullPcm, collected)
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `poll timeout with empty tempFile invokes onTimeout and calls error`() {
        val emptyFile = File.createTempFile("wav_empty_", ".wav")
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            var timeoutCalled = 0
            val sink = RecordingSink(maxBufferSize = 4)

            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = emptyFile,
                isCancelled = { false },
                onCancelEngine = {},
                onTimeout = { timeoutCalled++ },
                pollTimeoutMs = 20L,
            )

            assertEquals(1, timeoutCalled)
            assertEquals(0, sink.doneCount)
            assertEquals(listOf(TextToSpeech.ERROR_NETWORK_TIMEOUT), sink.errors)
        } finally {
            emptyFile.delete()
        }
    }

    @Test
    fun `rangeStart arriving before BeginSynthesis is buffered and emitted strictly after start`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))
        queue.offer(BridgeEvent.AudioChunk(byteArrayOf(1, 2, 3, 4)))
        queue.offer(BridgeEvent.Done)
        // Trailing RangeStart after Done must never be emitted
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 12, end = 17))

        val sink = RecordingSink(maxBufferSize = 4)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(
            listOf(
                Triple(4800, 0, 5),
                Triple(9600, 6, 11),
            ),
            sink.rangeStarts,
        )
        assertEquals(
            listOf(
                "start",
                "range:4800:0:5",
                "range:9600:6:11",
                "audio:4",
                "done",
            ),
            sink.callOrder,
        )
    }

    @Test
    fun `rangeStart before Error without BeginSynthesis is discarded and never emitted`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))

        val sink = RecordingSink()
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(0, sink.startCount)
        assertEquals(emptyList<Triple<Int, Int, Int>>(), sink.rangeStarts)
        assertEquals(listOf("error:${TextToSpeech.ERROR_SYNTHESIS}"), sink.callOrder)
    }

    @Test
    fun `rangeStart buffered before Done without BeginSynthesis flushes after start and before done`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink()
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(
            listOf("start", "range:4800:0:5", "done"),
            sink.callOrder,
        )
    }

    @Test
    fun `normalizeRangeStart handles FileSynthesisCallback swapped and standard argument orders`() {
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 90, start = 4800, end = 0, frame = 5),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 0, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 90, start = 0, end = 0, frame = 5),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 90, start = 0, end = 5, frame = 4800),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 6000, start = 0, end = 5, frame = 4800),
        )
        assertNull(
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 90, start = -1, end = 0, frame = 5),
        )
    }

    @Test
    fun `normalizeRangeStart preserves standard calls with low frame indices up to 200`() {
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 12, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 500, start = 0, end = 5, frame = 12),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 40, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 500, start = 0, end = 5, frame = 40),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 120, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 500, start = 0, end = 5, frame = 120),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 200, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 500, start = 0, end = 5, frame = 200),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 25, start = 10, end = 18),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 500, start = 10, end = 18, frame = 25),
        )
    }

    @Test
    fun `normalizeRangeStart still detects AOSP swapped calls when standard span fails plausibility`() {
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 100, start = 250, end = 256),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 600, start = 100, end = 250, frame = 256),
        )
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 0, start = 36, end = 40),
            GoogleTtsPcmBridge.normalizeRangeStart(textLength = 500, start = 0, end = 36, frame = 40),
        )
    }

    @Test
    fun `Star voice de-quantizes 4800, 9600, 14400 using acoustic speech onset`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        // 960 silent frames (< 130 amplitude) followed by active speech starting exactly at frame 960.
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 960, amplitude = 20)))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 480, amplitude = 1500)))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 12, end = 18))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-star02-voicelm-embedded",
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(
            listOf(
                Triple(960, 0, 5),
                Triple(7200, 6, 11),
                Triple(12_000, 12, 18),
            ),
            sink.rangeStarts,
        )
        assertEquals(
            listOf(
                "start",
                "audio:1920",
                "audio:960",
                "range:960:0:5",
                "range:7200:6:11",
                "range:12000:12:18",
                "done",
            ),
            sink.callOrder,
        )
    }

    @Test
    fun `non-Star voice passes quantized-looking frames through untouched`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 960, amplitude = 20)))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 480, amplitude = 1500)))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_400, start = 12, end = 18))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-sfg-local",
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(
            listOf(
                Triple(4800, 0, 5),
                Triple(9600, 6, 11),
                Triple(14_400, 12, 18),
            ),
            sink.rangeStarts,
        )
    }

    @Test
    fun `Star voice passes unquantized frame values through untouched`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 600, amplitude = 1500)))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 300, start = 0, end = 2))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 5100, start = 3, end = 8))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 8900, start = 9, end = 14))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-star11-local",
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(
            listOf(
                Triple(300, 0, 2),
                Triple(5100, 3, 8),
                Triple(8900, 9, 14),
            ),
            sink.rangeStarts,
        )
    }

    @Test
    fun `Star voice preserves monotonic non-decreasing clamping when multiple words share a bucket`() {
        val adjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star04-voicelm-embedded",
            initialSampleRateHz = 24_000,
        )
        // Silent lead of 3000 frames (125 ms > step/2 = 2400 frames), then active speech at frame 3000.
        adjuster.onPcmFrames(pcm16MonoSamples(count = 3000, amplitude = 0))
        adjuster.onPcmFrames(pcm16MonoSamples(count = 200, amplitude = 1000))
        assertEquals(3000L, adjuster.firstActiveFrame)

        // Two words quantized into the first 4800-frame bucket: word 0 -> 3000, word 1 -> clamped >= 3000.
        assertEquals(3000, adjuster.adjustMarker(4800))
        assertEquals(3000, adjuster.adjustMarker(4800))
        // Two words quantized into the 9600-frame bucket: both map to 7200 monotonically.
        assertEquals(7200, adjuster.adjustMarker(9600))
        assertEquals(7200, adjuster.adjustMarker(9600))
        // Boundary tolerance +-2 still triggers de-quantization.
        assertEquals(11_998, adjuster.adjustMarker(14_398))
    }

    @Test
    fun `Star voice flushes buffered RangeStart before Done even without active audio`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        // Fewer than 4800 silent frames -> still buffering until Done arrives.
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1000, amplitude = 10)))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-star02-local",
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(listOf(Triple(2400, 0, 5)), sink.rangeStarts)
        assertEquals(listOf("start", "audio:2000", "range:2400:0:5", "done"), sink.callOrder)
    }

    @Test
    fun `Star voice stops buffering once streamedFrames reaches quantization step even if silent`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 4800, amplitude = 0)))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 16_384)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-star08-local",
            isCancelled = { false },
            onCancelEngine = {},
        )

        assertEquals(
            listOf(
                Triple(2400, 0, 5),
                Triple(7200, 6, 11),
            ),
            sink.rangeStarts,
        )
        assertEquals(
            listOf("start", "audio:9600", "range:2400:0:5", "range:7200:6:11", "done"),
            sink.callOrder,
        )
    }

    @Test
    fun `TextProto pre-start Error automatically logs warning and retries once as plain text`() {
        val sink = RecordingSink(maxBufferSize = 4)
        val warnings = mutableListOf<String>()
        val attemptsWithTextProto = mutableListOf<Boolean>()

        GoogleTtsPcmBridge.runSynthesisWithTextProtoFallback(
            useTextProto = true,
            sink = sink,
            onFallbackWarning = { warnings += it },
        ) { withTextProto ->
            attemptsWithTextProto += withTextProto
            val queue = LinkedBlockingQueue<BridgeEvent>()
            if (withTextProto) {
                queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
            } else {
                queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                queue.offer(BridgeEvent.AudioChunk(byteArrayOf(1, 2, 3, 4)))
                queue.offer(BridgeEvent.Done)
            }

            var deferredError: Int? = null
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                isCancelled = { false },
                onCancelEngine = {},
                onBeforePreStartError = if (withTextProto) {
                    { code ->
                        deferredError = code
                        true
                    }
                } else {
                    null
                },
            )
            deferredError?.let { code ->
                SynthesisAttemptResult.Failed(errorCode = code, canFallback = true)
            } ?: SynthesisAttemptResult.Completed
        }

        assertEquals(listOf(true, false), attemptsWithTextProto)
        assertEquals(1, warnings.size)
        assertEquals(1, sink.startCount)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), sink.chunks.single())
    }

    @Test
    fun `TextProto fallback failure emits error exactly once without further retries`() {
        val sink = RecordingSink()
        val warnings = mutableListOf<String>()
        val attemptsWithTextProto = mutableListOf<Boolean>()

        GoogleTtsPcmBridge.runSynthesisWithTextProtoFallback(
            useTextProto = true,
            sink = sink,
            onFallbackWarning = { warnings += it },
        ) { withTextProto ->
            attemptsWithTextProto += withTextProto
            SynthesisAttemptResult.Failed(
                errorCode = if (withTextProto) TextToSpeech.ERROR_INVALID_REQUEST else TextToSpeech.ERROR_SYNTHESIS,
                canFallback = withTextProto,
            )
        }

        assertEquals(listOf(true, false), attemptsWithTextProto)
        assertEquals(1, warnings.size)
        assertEquals(0, sink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), sink.errors)
    }

    @Test
    fun `error after BeginSynthesis does not retry and calls sink error immediately`() {
        val sink = RecordingSink()
        val warnings = mutableListOf<String>()
        val attemptsWithTextProto = mutableListOf<Boolean>()

        GoogleTtsPcmBridge.runSynthesisWithTextProtoFallback(
            useTextProto = true,
            sink = sink,
            onFallbackWarning = { warnings += it },
        ) { withTextProto ->
            attemptsWithTextProto += withTextProto
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
            queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))

            var deferredError: Int? = null
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                isCancelled = { false },
                onCancelEngine = {},
                onBeforePreStartError = if (withTextProto) {
                    { code ->
                        deferredError = code
                        true
                    }
                } else {
                    null
                },
            )
            deferredError?.let { code ->
                SynthesisAttemptResult.Failed(errorCode = code, canFallback = true)
            } ?: SynthesisAttemptResult.Completed
        }

        assertEquals(listOf(true), attemptsWithTextProto)
        assertEquals(0, warnings.size)
        assertEquals(1, sink.startCount)
        assertEquals(0, sink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), sink.errors)
    }

    @Test
    fun `plain-text attempt without TextProto does not retry on pre-start error`() {
        val sink = RecordingSink()
        val warnings = mutableListOf<String>()
        val attemptsWithTextProto = mutableListOf<Boolean>()

        GoogleTtsPcmBridge.runSynthesisWithTextProtoFallback(
            useTextProto = false,
            sink = sink,
            onFallbackWarning = { warnings += it },
        ) { withTextProto ->
            attemptsWithTextProto += withTextProto
            SynthesisAttemptResult.Failed(
                errorCode = TextToSpeech.ERROR_SYNTHESIS,
                canFallback = false,
            )
        }

        assertEquals(listOf(false), attemptsWithTextProto)
        assertEquals(0, warnings.size)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), sink.errors)
    }

    private fun writeTempWav(
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        extraJunkBeforeFmt: ByteArray? = null,
        extraListBeforeData: ByteArray? = null,
    ): File {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray(Charsets.US_ASCII))

        fun writeChunk(id: String, payload: ByteArray) {
            body.write(id.toByteArray(Charsets.US_ASCII))
            body.write(intLe(payload.size))
            body.write(payload)
            if ((payload.size and 1) != 0) {
                body.write(0)
            }
        }

        if (extraJunkBeforeFmt != null) {
            writeChunk("JUNK", extraJunkBeforeFmt)
        }

        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val fmtPayload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
        }.array()
        writeChunk("fmt ", fmtPayload)

        if (extraListBeforeData != null) {
            writeChunk("LIST", extraListBeforeData)
        }

        writeChunk("data", pcmData)

        val bodyBytes = body.toByteArray()
        val file = File.createTempFile("wav_test_", ".wav")
        file.outputStream().use { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            out.write(intLe(bodyBytes.size))
            out.write(bodyBytes)
        }
        return file
    }

    @Test
    fun `Star voice WAV tail recovery discovers firstActiveFrame before flushing buffered RangeStart`() {
        val fullPcm = pcm16MonoSamples(count = 960, amplitude = 0) +
            pcm16MonoSamples(count = 480, amplitude = 1200)
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
        )
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 8192)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                voiceName = "en-us-x-star02-local",
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(listOf(Triple(960, 0, 5)), sink.rangeStarts)
            assertEquals(1, sink.doneCount)
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `Star voice WAV tail recovery flushes pending RangeStart immediately on onset chunk`() {
        // 960 silent frames (1920 bytes) + 480 active frames (960 bytes) = 2880 bytes total.
        // With maxBufferSize = 2048, chunk 1 crosses frame 960 and discovers firstActiveFrame.
        val fullPcm = pcm16MonoSamples(count = 960, amplitude = 0) +
            pcm16MonoSamples(count = 480, amplitude = 1200)
        val wavFile = writeTempWav(
            pcmData = fullPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
        )
        try {
            val queue = LinkedBlockingQueue<BridgeEvent>()
            queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
            queue.offer(BridgeEvent.Done)

            val sink = RecordingSink(maxBufferSize = 2048)
            GoogleTtsPcmBridge.driveSynthesisEvents(
                queue = queue,
                sink = sink,
                tempFile = wavFile,
                voiceName = "en-us-x-star02-local",
                isCancelled = { false },
                onCancelEngine = {},
            )

            assertEquals(
                listOf("start", "audio:2048", "range:960:0:5", "audio:832", "done"),
                sink.callOrder,
            )
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `sticky UtteranceSession range-start order resolves ambiguous word 1+ (0, 6, 11)`() {
        val swappedSession = UtteranceSession(textLength = 20)
        // Word 0: (start=0, end=0, frame=5) -> standardValid=false, swappedValid=true -> AOSP_SWAPPED
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 0, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(swappedSession, start = 0, end = 0, frame = 5),
        )
        assertEquals(RangeStartOrder.AOSP_SWAPPED, swappedSession.detectedRangeStartOrder)

        // Word 1: (start=0, end=6, frame=11) is valid under BOTH orders; sticky AOSP_SWAPPED must win.
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 0, start = 6, end = 11),
            GoogleTtsPcmBridge.normalizeRangeStart(swappedSession, start = 0, end = 6, frame = 11),
        )

        val standardSession = UtteranceSession(textLength = 20)
        // Word 0: (start=0, end=5, frame=4800) -> frame > textLength -> unambiguously STANDARD
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5),
            GoogleTtsPcmBridge.normalizeRangeStart(standardSession, start = 0, end = 5, frame = 4800),
        )
        assertEquals(RangeStartOrder.STANDARD, standardSession.detectedRangeStartOrder)

        // Subsequent ambiguous call keeps STANDARD order
        assertEquals(
            BridgeEvent.RangeStart(markerInFrames = 11, start = 0, end = 6),
            GoogleTtsPcmBridge.normalizeRangeStart(standardSession, start = 0, end = 6, frame = 11),
        )
    }

    @Test
    fun `StarRangeAdjuster detects onset for 8-bit, float, and stereo PCM and clamps late activeFrame`() {
        // 8-bit unsigned PCM: 128 is silence; 129 -> abs(129-128)*256 = 256 >= 130
        val pcm8Adjuster = StarRangeAdjuster(voiceName = "en-us-x-star02-local")
        pcm8Adjuster.onPcmFrames(
            buffer = byteArrayOf(128.toByte(), 128.toByte(), 129.toByte(), 128.toByte()),
            audioFormat = AudioFormat.ENCODING_PCM_8BIT,
            channelCount = 1,
        )
        assertEquals(2L, pcm8Adjuster.firstActiveFrame)
        assertEquals(4L, pcm8Adjuster.streamedFrames)

        // 32-bit float PCM: NaN and 0.0f ignored; 0.01f -> 0.01 * 32768 = 327.68 >= 130
        val floatBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(Float.NaN)
            putFloat(0.0f)
            putFloat(0.001f) // 32.768 < 130
            putFloat(-0.01f) // 327.68 >= 130 -> frame 3
        }.array()
        val floatAdjuster = StarRangeAdjuster(voiceName = "en-us-x-star04-local")
        floatAdjuster.onPcmFrames(
            buffer = floatBuf,
            audioFormat = AudioFormat.ENCODING_PCM_FLOAT,
            channelCount = 1,
        )
        assertEquals(3L, floatAdjuster.firstActiveFrame)
        assertEquals(4L, floatAdjuster.streamedFrames)

        // Stereo 16-bit PCM: ch0 silent, ch1 active on frame 1 -> firstActiveFrame == 1, streamedFrames == 2
        val stereoBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0) // frame 0 ch0
            putShort(10) // frame 0 ch1
            putShort(0) // frame 1 ch0
            putShort(500) // frame 1 ch1
        }.array()
        val stereoAdjuster = StarRangeAdjuster(voiceName = "en-us-x-star11-local")
        stereoAdjuster.onPcmFrames(
            buffer = stereoBuf,
            audioFormat = AudioFormat.ENCODING_PCM_16BIT,
            channelCount = 2,
        )
        assertEquals(1L, stereoAdjuster.firstActiveFrame)
        assertEquals(2L, stereoAdjuster.streamedFrames)

        // Clamp activeFrame with minOf(activeFrame, marker) in else branch
        val lateOnsetAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        lateOnsetAdjuster.onPcmFrames(pcm16MonoSamples(count = 10_000, amplitude = 0))
        lateOnsetAdjuster.onPcmFrames(pcm16MonoSamples(count = 100, amplitude = 1000))
        assertEquals(10_000L, lateOnsetAdjuster.firstActiveFrame)

        // Word 0 at 4800 -> centered 2400; Word 1 at 9600 -> clamped to minOf(10000, 9600) = 9600
        assertEquals(2400, lateOnsetAdjuster.adjustMarker(4800))
        assertEquals(9600, lateOnsetAdjuster.adjustMarker(9600))
        // Word 2 at 14400 -> centered 12000 >= 10000
        assertEquals(12_000, lateOnsetAdjuster.adjustMarker(14_400))

        // Mid-bucket activeFrame (8000 between 7200 and 9600) still holds word 1 until 8000
        val midOnsetAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        midOnsetAdjuster.onPcmFrames(pcm16MonoSamples(count = 8_000, amplitude = 0))
        midOnsetAdjuster.onPcmFrames(pcm16MonoSamples(count = 100, amplitude = 1000))
        assertEquals(2400, midOnsetAdjuster.adjustMarker(4800))
        assertEquals(8000, midOnsetAdjuster.adjustMarker(9600))
    }

    private class FakeBridgeTtsHandle(
        val id: String,
        private val onBindVoice: (String) -> Boolean = { true },
        private val onSynthesize: (text: String, textProtoBytes: ByteArray?, utteranceId: String, sessions: Map<String, UtteranceSession>) -> Int,
    ) : BridgeTtsHandle {
        val events = mutableListOf<String>()
        var boundVoice: String? = null

        override fun bindVoice(voiceName: String): Boolean {
            events += "bind:$voiceName"
            val ok = onBindVoice(voiceName)
            if (ok) boundVoice = voiceName
            return ok
        }

        override fun applyProsody(speechRate: Float, pitch: Float) {
            events += "prosody"
        }

        var sessionsRef: Map<String, UtteranceSession> = emptyMap()

        override fun synthesizeToFile(
            text: String,
            textProtoBytes: ByteArray?,
            tempFile: File,
            utteranceId: String,
        ): Int {
            events += "synth:${textProtoBytes != null}:bound=${boundVoice != null}"
            return onSynthesize(text, textProtoBytes, utteranceId, sessionsRef)
        }

        override fun stop() {
            events += "stop"
        }
    }

    @Test
    fun `TextProto fallback rebinds matchedVoice after rebind or invalidation before Attempt 2`() {
        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val warnings = mutableListOf<String>()
        val sink = RecordingSink(maxBufferSize = 8)
        var ensureCalls = 0
        val invalidated = mutableListOf<String?>()

        lateinit var engine2: FakeBridgeTtsHandle
        val engine1 = FakeBridgeTtsHandle(
            id = "e1",
            onSynthesize = { _, textProtoBytes, _, _ ->
                assertNotNull(textProtoBytes)
                TextToSpeech.ERROR // Triggers invalidate + rebind to engine2 inside Attempt 1
            },
        ).also {
            it.boundVoice = "en-us-x-star02-local"
            it.sessionsRef = sessions
        }

        engine2 = FakeBridgeTtsHandle(
            id = "e2",
            onBindVoice = { true },
            onSynthesize = { _, textProtoBytes, utteranceId, map ->
                val session = map[utteranceId]!!
                if (textProtoBytes != null) {
                    // Attempt 1 on rebound engine2 still fails on TextProto -> pre-start Error triggers Attempt 2
                    session.queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                } else {
                    // Attempt 2 without TextProto succeeds on engine2
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.AudioChunk(byteArrayOf(1, 2, 3, 4)))
                    session.queue.offer(BridgeEvent.Done)
                }
                TextToSpeech.SUCCESS
            },
        ).also { it.sessionsRef = sessions }

        GoogleTtsPcmBridge.synthesizeWithFallback(
            rawText = "Hello. World.",
            matchedVoiceName = "en-us-x-star02-local",
            normalizedRate = 1.0f,
            normalizedPitch = 1.0f,
            useTextProto = true,
            sink = sink,
            initialHandle = engine1,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = {
                ensureCalls++
                engine2
            },
            invalidateHandle = { handle ->
                invalidated += (handle as? FakeBridgeTtsHandle)?.id
            },
            createTempFile = { File.createTempFile("bridge_rebind_", ".wav") },
            isStopOrShutdown = { false },
            onFallbackWarning = { warnings += it },
        )

        assertEquals(listOf("e1"), invalidated)
        assertEquals(1, ensureCalls)
        assertEquals(
            listOf("prosody", "synth:true:bound=true"),
            engine1.events,
        )
        assertEquals(
            listOf(
                "bind:en-us-x-star02-local",
                "prosody",
                "synth:true:bound=true",
                "prosody",
                "synth:false:bound=true",
            ),
            engine2.events,
        )
        assertEquals(1, warnings.size)
        assertEquals(1, sink.doneCount)
        assertEquals(0, sink.errors.size)

        // Also verify: when voiceBoundOnActiveEngine starts false (e.g., after external invalidation),
        // Attempt 2 always binds matchedVoice before synthesizeToFile.
        val unboundSessions = ConcurrentHashMap<String, UtteranceSession>()
        val unboundSink = RecordingSink(maxBufferSize = 8)
        val unboundEngine = FakeBridgeTtsHandle(
            id = "unbound",
            onBindVoice = { true },
            onSynthesize = { _, textProtoBytes, utteranceId, map ->
                val session = map[utteranceId]!!
                if (textProtoBytes != null) {
                    session.queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                } else {
                    session.queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
                    session.queue.offer(BridgeEvent.Done)
                }
                TextToSpeech.SUCCESS
            },
        ).also { it.sessionsRef = unboundSessions }

        GoogleTtsPcmBridge.synthesizeWithFallback(
            rawText = "Hello. World.",
            matchedVoiceName = "en-us-x-star02-local",
            normalizedRate = 1.0f,
            normalizedPitch = 1.0f,
            useTextProto = true,
            sink = unboundSink,
            initialHandle = unboundEngine,
            initialVoiceBound = false,
            activeUtterances = unboundSessions,
            ensureHandle = { unboundEngine },
            invalidateHandle = {},
            createTempFile = { File.createTempFile("bridge_unbound_", ".wav") },
            isStopOrShutdown = { false },
            onFallbackWarning = {},
        )

        assertTrue(unboundEngine.events.first() == "bind:en-us-x-star02-local")
        assertTrue(unboundEngine.events.contains("synth:false:bound=true"))
        assertEquals(1, unboundSink.doneCount)
    }

    @Test
    fun `TextProto fallback fails cleanly with canFallback false when rebind or setVoice fails`() {
        val sessions = ConcurrentHashMap<String, UtteranceSession>()
        val warnings = mutableListOf<String>()
        val sink = RecordingSink(maxBufferSize = 8)

        val engine1 = FakeBridgeTtsHandle(
            id = "e1",
            onSynthesize = { _, _, _, _ -> TextToSpeech.ERROR },
        ).also {
            it.boundVoice = "en-us-x-star02-local"
            it.sessionsRef = sessions
        }
        val engine2 = FakeBridgeTtsHandle(
            id = "e2",
            onBindVoice = { false }, // Rebind fails to bind matchedVoice
            onSynthesize = { _, _, _, _ -> error("Must not call synthesizeToFile when bindVoice fails") },
        ).also { it.sessionsRef = sessions }

        GoogleTtsPcmBridge.synthesizeWithFallback(
            rawText = "Hello. World.",
            matchedVoiceName = "en-us-x-star02-local",
            normalizedRate = 1.0f,
            normalizedPitch = 1.0f,
            useTextProto = true,
            sink = sink,
            initialHandle = engine1,
            initialVoiceBound = true,
            activeUtterances = sessions,
            ensureHandle = { engine2 },
            invalidateHandle = {},
            createTempFile = { File.createTempFile("bridge_failbind_", ".wav") },
            isStopOrShutdown = { false },
            onFallbackWarning = { warnings += it },
        )

        assertEquals(listOf("bind:en-us-x-star02-local"), engine2.events)
        assertEquals(0, warnings.size)
        assertEquals(0, sink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), sink.errors)
    }

    @Test
    fun `stop and shutdown races block TextProto Attempt 2 fallback`() {
        // Case 1: session.cancelled becomes true before pre-start Error is processed
        val cancelSessions = ConcurrentHashMap<String, UtteranceSession>()
        val cancelSink = RecordingSink(maxBufferSize = 8)
        val attemptCount1 = AtomicInteger(0)
        val cancelEngine = FakeBridgeTtsHandle(
            id = "cancel",
            onSynthesize = { _, _, utteranceId, map ->
                attemptCount1.incrementAndGet()
                val session = map[utteranceId]!!
                session.cancelled.set(true)
                session.queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                TextToSpeech.SUCCESS
            },
        ).also {
            it.boundVoice = "en-us-x-star02-local"
            it.sessionsRef = cancelSessions
        }

        GoogleTtsPcmBridge.synthesizeWithFallback(
            rawText = "Hello. World.",
            matchedVoiceName = "en-us-x-star02-local",
            normalizedRate = 1.0f,
            normalizedPitch = 1.0f,
            useTextProto = true,
            sink = cancelSink,
            initialHandle = cancelEngine,
            initialVoiceBound = true,
            activeUtterances = cancelSessions,
            ensureHandle = { cancelEngine },
            invalidateHandle = {},
            createTempFile = { File.createTempFile("bridge_cancel_", ".wav") },
            isStopOrShutdown = { false },
            onFallbackWarning = {},
        )

        assertEquals(1, attemptCount1.get())
        assertEquals(1, cancelSink.doneCount)
        assertEquals(0, cancelSink.errors.size)

        // Case 2: shutdown/stopGeneration flips after Attempt 1 enqueue/pre-start error -> Attempt 2 blocked
        val shutdownSessions = ConcurrentHashMap<String, UtteranceSession>()
        val shutdownSink = RecordingSink(maxBufferSize = 8)
        val shutdownTriggered = AtomicBoolean(false)
        val attemptCount2 = AtomicInteger(0)
        val shutdownEngine = FakeBridgeTtsHandle(
            id = "shutdown",
            onSynthesize = { _, _, utteranceId, map ->
                attemptCount2.incrementAndGet()
                val session = map[utteranceId]!!
                session.queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                shutdownTriggered.set(true)
                TextToSpeech.SUCCESS
            },
        ).also {
            it.boundVoice = "en-us-x-star02-local"
            it.sessionsRef = shutdownSessions
        }

        GoogleTtsPcmBridge.synthesizeWithFallback(
            rawText = "Hello. World.",
            matchedVoiceName = "en-us-x-star02-local",
            normalizedRate = 1.0f,
            normalizedPitch = 1.0f,
            useTextProto = true,
            sink = shutdownSink,
            initialHandle = shutdownEngine,
            initialVoiceBound = true,
            activeUtterances = shutdownSessions,
            ensureHandle = { shutdownEngine },
            invalidateHandle = {},
            createTempFile = { File.createTempFile("bridge_shutdown_", ".wav") },
            isStopOrShutdown = { shutdownTriggered.get() },
            onFallbackWarning = {},
        )

        assertEquals(1, attemptCount2.get())
        assertEquals(0, shutdownSink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_INVALID_REQUEST), shutdownSink.errors)
    }

    private fun pcm16MonoSamples(count: Int, amplitude: Short): ByteArray {
        val buf = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) {
            buf.putShort(amplitude)
        }
        return buf.array()
    }

    private fun intLe(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
