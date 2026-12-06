package io.github.chenye.genaitts.tts

import android.media.AudioFormat
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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
    fun `RangeStartOrderDetector handles unambiguous swapped, standard, and invalid callbacks`() {
        val swappedDetector = RangeStartOrderDetector("Hello world, this is a test sentence for verification.")
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5)),
            swappedDetector.onRangeStart(4800, 0, 5),
        )
        assertEquals(RangeStartOrder.AOSP_SWAPPED, swappedDetector.detectedOrder)

        val zeroMarkerSwapped = RangeStartOrderDetector("Hello world, this is a test sentence for verification.")
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 0, start = 0, end = 5)),
            zeroMarkerSwapped.onRangeStart(0, 0, 5),
        )
        assertEquals(RangeStartOrder.AOSP_SWAPPED, zeroMarkerSwapped.detectedOrder)

        val standardDetector = RangeStartOrderDetector("Hello world, this is a test sentence for verification.")
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5)),
            standardDetector.onRangeStart(0, 5, 4800),
        )
        assertEquals(RangeStartOrder.STANDARD, standardDetector.detectedOrder)

        assertEquals(emptyList<BridgeEvent.RangeStart>(), standardDetector.onRangeStart(-1, 0, 5))
    }

    @Test
    fun `RangeStartOrderDetector buffers (10, 12, 18) without poisoning and disambiguates on subsequent callbacks`() {
        // Case 1: Long text (> 4800 chars) where (10, 12, 18) and (19, 25, 4800) are BOTH numerically valid.
        // Monotonic frame jump (18 -> 4800) vs adjacent text advance (12 -> 19) proves STANDARD without guessing.
        val longText = "Check the it word here and keep reading. " + "word ".repeat(1200)
        val longDetector = RangeStartOrderDetector(longText)
        assertEquals(emptyList<BridgeEvent.RangeStart>(), longDetector.onRangeStart(10, 12, 18))
        assertNull(longDetector.detectedOrder)

        assertEquals(
            listOf(
                BridgeEvent.RangeStart(markerInFrames = 18, start = 10, end = 12),
                BridgeEvent.RangeStart(markerInFrames = 4800, start = 19, end = 25),
            ),
            longDetector.onRangeStart(19, 25, 4800),
        )
        assertEquals(RangeStartOrder.STANDARD, longDetector.detectedOrder)

        // Case 2: (10, 12, 18) followed by (4800, 19, 25) -> standardValid=false proves AOSP_SWAPPED.
        val swappedDetector = RangeStartOrderDetector(longText)
        assertEquals(emptyList<BridgeEvent.RangeStart>(), swappedDetector.onRangeStart(10, 12, 18))
        assertNull(swappedDetector.detectedOrder)

        assertEquals(
            listOf(
                BridgeEvent.RangeStart(markerInFrames = 10, start = 12, end = 18),
                BridgeEvent.RangeStart(markerInFrames = 4800, start = 19, end = 25),
            ),
            swappedDetector.onRangeStart(4800, 19, 25),
        )
        assertEquals(RangeStartOrder.AOSP_SWAPPED, swappedDetector.detectedOrder)

        // Case 3: Short text where callback 2 exceeds textLength (4800 > text.length) -> locks STANDARD.
        val shortDetector = RangeStartOrderDetector("Check the it word here today.")
        assertEquals(emptyList<BridgeEvent.RangeStart>(), shortDetector.onRangeStart(10, 12, 18))
        assertNull(shortDetector.detectedOrder)
        assertEquals(
            listOf(
                BridgeEvent.RangeStart(markerInFrames = 18, start = 10, end = 12),
                BridgeEvent.RangeStart(markerInFrames = 4800, start = 13, end = 17),
            ),
            shortDetector.onRangeStart(13, 17, 4800),
        )
        assertEquals(RangeStartOrder.STANDARD, shortDetector.detectedOrder)
    }

    @Test
    fun `RangeStartOrderDetector flushes ambiguous callbacks on Done using deterministic word-boundary alignment`() {
        // Indices: "Read this it works well." -> 10..12 is "it", 12..18 is " works" (leading space, mid-text).
        val stdText = "Read this it works well."
        val stdDetector = RangeStartOrderDetector(stdText)
        assertEquals(emptyList<BridgeEvent.RangeStart>(), stdDetector.onRangeStart(10, 12, 18))
        assertNull(stdDetector.detectedOrder)
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 18, start = 10, end = 12)),
            stdDetector.flush(),
        )
        assertEquals(RangeStartOrder.STANDARD, stdDetector.detectedOrder)

        // Indices: "Say the word hello now." -> 10..13 is "rd ", 13..18 is "hello" -> AOSP_SWAPPED aligns cleanly.
        val swapText = "Say the word hello now."
        val swapDetector = RangeStartOrderDetector(swapText)
        assertEquals(emptyList<BridgeEvent.RangeStart>(), swapDetector.onRangeStart(10, 13, 18))
        assertNull(swapDetector.detectedOrder)
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 10, start = 13, end = 18)),
            swapDetector.flush(),
        )
        assertEquals(RangeStartOrder.AOSP_SWAPPED, swapDetector.detectedOrder)
    }

    @Test
    fun `Star voice de-quantizes 4800, 9600, 14400 using 1-bucket lookahead and acoustic speech onset`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        // 960 silent frames followed by 480 active frames (> -48 dBFS over 10 ms RMS window) at frame 960.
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
                Triple(4800, 6, 11),
                Triple(9600, 12, 18),
            ),
            sink.rangeStarts,
        )
        assertEquals(
            listOf(
                "start",
                "audio:1920",
                "audio:960",
                "range:960:0:5",
                "range:4800:6:11",
                "range:9600:12:18",
                "done",
            ),
            sink.callOrder,
        )
    }

    @Test
    fun `Star voice 1-bucket proportional interpolation produces strictly distinct monotonic frames`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        // Speech starts at frame 3000 inside 10 ms RMS window [2880, 3120) -> firstActiveFrame = 2880.
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 3000, amplitude = 0)))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 480, amplitude = 1200)))
        // Bucket 4800: two words "Hi" (len 2) and "there" (len 5) in [2880, 4800) -> 2880, 3428.
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 2))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 3, end = 8))
        // Bucket 9600: two words "my" (len 2) and "friend" (len 6) in [4800, 9600) -> 4800, 6000.
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 9, end = 11))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 12, end = 18))
        // Bucket 14398 (within +-2 tolerance of 14400): three equal-length words in [9600, 14400) -> 9600, 11200, 12800.
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_398, start = 19, end = 23))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_398, start = 24, end = 28))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 14_398, start = 29, end = 33))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 16_384)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            voiceName = "en-us-x-star04-voicelm-embedded",
            isCancelled = { false },
            onCancelEngine = {},
        )

        val frames = sink.rangeStarts.map { it.first }
        assertEquals(listOf(2880, 3428, 4800, 6000, 9600, 11_200, 12_800), frames)
        for (i in 1 until frames.size) {
            assertTrue("Expected strictly increasing frames, got $frames", frames[i] > frames[i - 1])
        }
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
    fun `Star voice flushes buffered bucket on Stopped and started Error`() {
        val stoppedQueue = LinkedBlockingQueue<BridgeEvent>()
        stoppedQueue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        stoppedQueue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1200, amplitude = 1200)))
        stoppedQueue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 2))
        stoppedQueue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 3, end = 7))
        stoppedQueue.offer(BridgeEvent.Stopped)

        val stoppedSink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = stoppedQueue,
            sink = stoppedSink,
            voiceName = "en-us-x-star02-local",
            isCancelled = { false },
            onCancelEngine = {},
        )
        assertEquals(listOf(Triple(0, 0, 2), Triple(1600, 3, 7)), stoppedSink.rangeStarts)
        assertEquals(1, stoppedSink.doneCount)

        val errorQueue = LinkedBlockingQueue<BridgeEvent>()
        errorQueue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        errorQueue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 1200, amplitude = 1200)))
        errorQueue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 2))
        errorQueue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 3, end = 7))
        errorQueue.offer(BridgeEvent.Error(TextToSpeech.ERROR_SYNTHESIS))

        val errorSink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = errorQueue,
            sink = errorSink,
            voiceName = "en-us-x-star02-local",
            isCancelled = { false },
            onCancelEngine = {},
        )
        assertEquals(listOf(Triple(0, 0, 2), Triple(1600, 3, 7)), errorSink.rangeStarts)
        assertEquals(listOf(TextToSpeech.ERROR_SYNTHESIS), errorSink.errors)
    }

    @Test
    fun `Star voice flushes buffered RangeStart before Done even without active audio`() {
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        // Fewer than 12_000 silent frames -> still buffering until Done arrives.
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
    fun `Star voice buffers onset beyond 200 ms up to 500 ms before falling back`() {
        // Leading silence of 300 ms (7200 frames > 200 ms stepFrames=4800) followed by speech at 7200.
        val lateAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star08-local",
            initialSampleRateHz = 24_000,
        )
        lateAdjuster.onPcmFrames(pcm16MonoSamples(count = 4800, amplitude = 0))
        assertTrue(lateAdjuster.shouldBufferForOnset())
        lateAdjuster.onPcmFrames(pcm16MonoSamples(count = 2400, amplitude = 0))
        assertTrue(lateAdjuster.shouldBufferForOnset())
        lateAdjuster.onPcmFrames(pcm16MonoSamples(count = 480, amplitude = 1200))
        assertEquals(7200L, lateAdjuster.firstActiveFrame)
        assertFalse(lateAdjuster.shouldBufferForOnset())

        // Once 500 ms (12_000 frames) of pure silence passes, onset buffering stops and falls back.
        val queue = LinkedBlockingQueue<BridgeEvent>()
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5))
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 9600, start = 6, end = 11))
        queue.offer(BridgeEvent.AudioChunk(pcm16MonoSamples(count = 12_000, amplitude = 0)))
        queue.offer(BridgeEvent.Done)

        val sink = RecordingSink(maxBufferSize = 32_768)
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
                Triple(4800, 6, 11),
            ),
            sink.rangeStarts,
        )
        assertEquals(
            listOf("start", "audio:24000", "range:2400:0:5", "range:4800:6:11", "done"),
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
    fun `Star voice WAV tail recovery discovers firstActiveFrame before flushing buffered bucket`() {
        // 960 silent frames (1920 bytes) + 480 active frames (960 bytes) = 2880 bytes total.
        // With maxBufferSize = 2048, chunk 1 crosses frame 960 and discovers firstActiveFrame=960,
        // while 1-bucket lookahead holds bucket 4800 until WAV tail finishes and Done flushes.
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
                listOf("start", "audio:2048", "audio:832", "range:960:0:5", "done"),
                sink.callOrder,
            )
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `sticky UtteranceSession orderDetector resolves ambiguous word 1+ (0, 6, 11)`() {
        val swappedSession = UtteranceSession(rawText = "Hello world test one")
        // Word 0: (start=0, end=0, frame=5) -> standardValid=false, swappedValid=true -> AOSP_SWAPPED
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 0, start = 0, end = 5)),
            swappedSession.orderDetector.onRangeStart(arg0 = 0, arg1 = 0, arg2 = 5),
        )
        assertEquals(RangeStartOrder.AOSP_SWAPPED, swappedSession.detectedRangeStartOrder)

        // Word 1: (start=0, end=6, frame=11) is valid under BOTH orders; sticky AOSP_SWAPPED must win.
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 0, start = 6, end = 11)),
            swappedSession.orderDetector.onRangeStart(arg0 = 0, arg1 = 6, arg2 = 11),
        )

        val standardSession = UtteranceSession(rawText = "Hello world test one")
        // Word 0: (start=0, end=5, frame=4800) -> frame > textLength -> unambiguously STANDARD
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5)),
            standardSession.orderDetector.onRangeStart(arg0 = 0, arg1 = 5, arg2 = 4800),
        )
        assertEquals(RangeStartOrder.STANDARD, standardSession.detectedRangeStartOrder)

        // Subsequent ambiguous call keeps STANDARD order
        assertEquals(
            listOf(BridgeEvent.RangeStart(markerInFrames = 11, start = 0, end = 6)),
            standardSession.orderDetector.onRangeStart(arg0 = 0, arg1 = 6, arg2 = 11),
        )
    }

    @Test
    fun `StarRangeAdjuster 10 ms RMS onset ignores single-sample spikes across 8-bit, float, and stereo PCM`() {
        // 24 kHz -> 10 ms RMS window = 240 frames; -48 dBFS ~ 0.00398.
        // 8-bit unsigned PCM: 128 is silence; single spike 129 in 240-frame window has RMS = 0.0005 < 0.00398 (ignored).
        val pcm8Adjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        val pcm8SilentWithSpike = ByteArray(240) { 128.toByte() }.apply {
            // Single-sample spike of 129 (1/128 / sqrt(240) ~= 0.0005 < 0.00398) must not trigger onset.
            this[50] = 129.toByte()
        }
        pcm8Adjuster.onPcmFrames(
            buffer = pcm8SilentWithSpike,
            audioFormat = AudioFormat.ENCODING_PCM_8BIT,
            channelCount = 1,
        )
        assertNull(pcm8Adjuster.firstActiveFrame)
        val pcm8Active = ByteArray(240) { 130.toByte() } // 2/128 = 0.0156 > 0.00398
        pcm8Adjuster.onPcmFrames(
            buffer = pcm8Active,
            audioFormat = AudioFormat.ENCODING_PCM_8BIT,
            channelCount = 1,
        )
        assertEquals(240L, pcm8Adjuster.firstActiveFrame)
        assertEquals(480L, pcm8Adjuster.streamedFrames)

        // 32-bit float PCM: NaN and single spike 0.02f ignored; sustained 0.01f over 240 frames triggers at frame 240.
        val floatBuf = ByteBuffer.allocate(480 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(Float.NaN)
            putFloat(0.02f) // single spike -> 0.02 / sqrt(240) = 0.00129 < 0.00398
            repeat(238) { putFloat(0.0f) }
            repeat(240) { putFloat(-0.01f) } // sustained 0.01 > 0.00398 -> window starting at frame 240
        }.array()
        val floatAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star04-local",
            initialSampleRateHz = 24_000,
        )
        floatAdjuster.onPcmFrames(
            buffer = floatBuf,
            audioFormat = AudioFormat.ENCODING_PCM_FLOAT,
            channelCount = 1,
        )
        assertEquals(240L, floatAdjuster.firstActiveFrame)
        assertEquals(480L, floatAdjuster.streamedFrames)

        // Stereo 16-bit PCM: window 0 (240 frames) has ch0=0, ch1=10; window 1 (240 frames) has ch0=0, ch1=500.
        val stereoBuf = ByteBuffer.allocate(480 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(240) {
                putShort(0)
                putShort(10)
            }
            repeat(240) {
                putShort(0)
                putShort(500)
            }
        }.array()
        val stereoAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star11-local",
            initialSampleRateHz = 24_000,
        )
        stereoAdjuster.onPcmFrames(
            buffer = stereoBuf,
            audioFormat = AudioFormat.ENCODING_PCM_16BIT,
            channelCount = 2,
        )
        assertEquals(240L, stereoAdjuster.firstActiveFrame)
        assertEquals(480L, stereoAdjuster.streamedFrames)

        // Late onset (7200 frames = 300 ms) clamps bucket 0 start < bucketEnd (4800), and subsequent buckets use max(prevEnd, end-step).
        val lateOnsetAdjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        lateOnsetAdjuster.onPcmFrames(pcm16MonoSamples(count = 7200, amplitude = 0))
        lateOnsetAdjuster.onPcmFrames(pcm16MonoSamples(count = 240, amplitude = 1000))
        assertEquals(7200L, lateOnsetAdjuster.firstActiveFrame)

        assertEquals(emptyList<BridgeEvent.RangeStart>(), lateOnsetAdjuster.submitRangeStart(BridgeEvent.RangeStart(4800, 0, 5)))
        val bucket0Out = lateOnsetAdjuster.submitRangeStart(BridgeEvent.RangeStart(9600, 6, 11))
        assertEquals(listOf(BridgeEvent.RangeStart(4799, 0, 5)), bucket0Out)
        val bucket1Out = lateOnsetAdjuster.submitRangeStart(BridgeEvent.RangeStart(14_400, 12, 18))
        assertEquals(listOf(BridgeEvent.RangeStart(4800, 6, 11)), bucket1Out)
        val bucket2Out = lateOnsetAdjuster.flush()
        assertEquals(listOf(BridgeEvent.RangeStart(9600, 12, 18)), bucket2Out)
    }

    @Test
    fun `EngineVoiceCache avoids repeated queries, refreshes once on cache miss, and invalidates on rebind`() {
        val star02 = GoogleVoiceCandidate(
            name = "en-us-x-star02-local",
            locale = Locale.US,
            isNetworkConnectionRequired = false,
            features = emptySet(),
        )
        val star05 = GoogleVoiceCandidate(
            name = "en-us-x-star05-local",
            locale = Locale.US,
            isNetworkConnectionRequired = false,
            features = emptySet(),
        )

        val fetchCount = AtomicInteger(0)
        var handleVoices = setOf(star02)
        var activeCache = EngineVoiceCache<GoogleVoiceCandidate>(
            fetchVoices = {
                fetchCount.incrementAndGet()
                handleVoices
            },
            nameOf = { it.name },
        )

        // First resolve populates cache (1 fetch); second resolve for same voice hits cache (still 1 fetch).
        val first = GoogleTtsPcmBridge.resolveVoiceWithCache(
            cache = activeCache,
            toCandidate = { it },
            requestedVoiceName = "en-us-x-star02-local",
            targetLocale = Locale.US,
            allowFallback = true,
        )
        val second = GoogleTtsPcmBridge.resolveVoiceWithCache(
            cache = activeCache,
            toCandidate = { it },
            requestedVoiceName = "en-us-x-star02-local",
            targetLocale = Locale.US,
            allowFallback = true,
        )
        assertEquals(star02, first)
        assertEquals(star02, second)
        assertEquals(1, fetchCount.get())

        // Newly installed voice missing from cache triggers exactly 1 fallback refresh (even when allowFallback = true).
        handleVoices = setOf(star02, star05)
        val missRefresh = GoogleTtsPcmBridge.resolveVoiceWithCache(
            cache = activeCache,
            toCandidate = { it },
            requestedVoiceName = "en-us-x-star05-local",
            targetLocale = Locale.US,
            allowFallback = true,
        )
        assertEquals(star05, missRefresh)
        assertEquals(2, fetchCount.get())

        // Subsequent lookup for star05 hits the refreshed cache with zero additional fetches.
        assertEquals(
            star05,
            GoogleTtsPcmBridge.resolveVoiceWithCache(
                cache = activeCache,
                toCandidate = { it },
                requestedVoiceName = "en-us-x-star05-local",
                targetLocale = Locale.US,
                allowFallback = true,
            ),
        )
        assertEquals(2, fetchCount.get())

        // Clearing the same cache instance forces a fresh query on the next lookup.
        activeCache.clear()
        assertEquals(
            star02,
            GoogleTtsPcmBridge.resolveVoiceWithCache(
                cache = activeCache,
                toCandidate = { it },
                requestedVoiceName = "en-us-x-star02-local",
                targetLocale = Locale.US,
                allowFallback = false,
            ),
        )
        assertEquals(3, fetchCount.get())

        // Cold empty cache calls fetchVoices() once (never double-fetches).
        val emptyFetchCount = AtomicInteger(0)
        val emptyCache = EngineVoiceCache<GoogleVoiceCandidate>(
            fetchVoices = {
                emptyFetchCount.incrementAndGet()
                emptySet()
            },
            nameOf = { it.name },
        )
        assertNull(
            GoogleTtsPcmBridge.resolveVoiceWithCache(
                cache = emptyCache,
                toCandidate = { it },
                requestedVoiceName = "en-us-x-star02-local",
                targetLocale = Locale.US,
                allowFallback = true,
            ),
        )
        assertEquals(1, emptyFetchCount.get())
    }

    @Test
    fun `EngineVoiceCache clear does not block on in-flight fetchVoices and rejects stale commit`() {
        val star02 = GoogleVoiceCandidate(
            name = "en-us-x-star02-local",
            locale = Locale.US,
            isNetworkConnectionRequired = false,
            features = emptySet(),
        )
        val star05 = GoogleVoiceCandidate(
            name = "en-us-x-star05-local",
            locale = Locale.US,
            isNetworkConnectionRequired = false,
            features = emptySet(),
        )

        val fetchStarted = CountDownLatch(1)
        val allowFetchReturn = CountDownLatch(1)
        val fetchCount = AtomicInteger(0)
        val cache = EngineVoiceCache<GoogleVoiceCandidate>(
            fetchVoices = {
                if (fetchCount.incrementAndGet() == 1) {
                    fetchStarted.countDown()
                    assertTrue(allowFetchReturn.await(5, TimeUnit.SECONDS))
                    setOf(star02)
                } else {
                    setOf(star05)
                }
            },
            nameOf = { it.name },
        )

        var firstResult: Set<GoogleVoiceCandidate>? = null
        val fetchFinished = CountDownLatch(1)
        val worker = Thread {
            firstResult = cache.getVoices(forceRefresh = false)
            fetchFinished.countDown()
        }
        worker.start()

        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
        // clear() must return immediately without blocking on the in-flight fetchVoices()
        cache.clear()
        allowFetchReturn.countDown()
        assertTrue(fetchFinished.await(5, TimeUnit.SECONDS))
        worker.join(5_000)

        assertEquals(setOf(star02), firstResult)
        // Because clear() bumped generation while fetch 1 was in-flight, stale result was NOT committed.
        assertEquals(setOf(star05), cache.getVoices(forceRefresh = false))
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun `StarRangeAdjuster handles bucket overflow when word count exceeds bucket width`() {
        // sampleRate=100 -> stepFrames = 20, rmsWindowFrames = 1
        val adjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 100,
        )
        adjuster.onPcmFrames(pcm16MonoSamples(count = 10, amplitude = 1500))
        assertEquals(0L, adjuster.firstActiveFrame)

        // Submit 25 words into bucket 20 (N=25 > bucket width 20).
        for (i in 0 until 25) {
            val start = i * 3
            assertEquals(
                emptyList<BridgeEvent.RangeStart>(),
                adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 20, start = start, end = start + 2)),
            )
        }
        val bucket1Out = adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 40, start = 75, end = 77))
        val bucket2Out = adjuster.flush()
        val allOut = bucket1Out + bucket2Out

        assertEquals(26, allOut.size)
        val frames = allOut.map { it.markerInFrames }
        for (i in 1 until frames.size) {
            assertTrue("Expected strictly increasing frames on overflow, got $frames", frames[i] > frames[i - 1])
        }
        assertEquals(0, frames.first())
        assertTrue(frames[25] > frames[24])
    }

    @Test
    fun `StarRangeAdjuster bounds first grid bucket by bucketFloor when marker is at least 2x step`() {
        // sampleRate=24_000 -> stepFrames = 4800, rmsWindowFrames = 240.
        val adjuster = StarRangeAdjuster(
            voiceName = "en-us-x-star02-local",
            initialSampleRateHz = 24_000,
        )
        adjuster.onPcmFrames(pcm16MonoSamples(count = 240, amplitude = 0))
        adjuster.onPcmFrames(pcm16MonoSamples(count = 240, amplitude = 1500))
        assertEquals(240L, adjuster.firstActiveFrame)

        // First grid marker arrives at 9600 (>= 2 * 4800): bucketFloor = 9600 - 4800 = 4800.
        assertEquals(
            emptyList<BridgeEvent.RangeStart>(),
            adjuster.submitRangeStart(BridgeEvent.RangeStart(markerInFrames = 9600, start = 0, end = 5)),
        )
        val flushed = adjuster.flush()
        assertEquals(listOf(BridgeEvent.RangeStart(markerInFrames = 4800, start = 0, end = 5)), flushed)
    }

    @Test
    fun `RangeStartOrderDetector flushes after MAX_BUFFERED_AMBIGUOUS = 16 callbacks and distinguishes invalid callbacks`() {
        val text = "ab ".repeat(30)
        val detector = RangeStartOrderDetector(text)

        // 15 strictly monotonic ambiguous callbacks where 0 <= arg0 < arg1 < arg2 <= text.length and jump < 240.
        for (i in 0 until 15) {
            val arg0 = i * 3
            val arg1 = i * 3 + 2
            val arg2 = i * 3 + 5
            val outcome = detector.onRangeStartWithStatus(arg0, arg1, arg2)
            assertEquals(emptyList<BridgeEvent.RangeStart>(), outcome.events)
            assertTrue("Callback $i should be marked buffered", outcome.buffered)
            assertNull(detector.detectedOrder)
        }

        // 16th ambiguous callback hits MAX_BUFFERED_AMBIGUOUS = 16 and flushes all 16 using word-boundary scoring.
        val flushOutcome = detector.onRangeStartWithStatus(15 * 3, 15 * 3 + 2, 15 * 3 + 5)
        assertFalse(flushOutcome.buffered)
        assertEquals(RangeStartOrder.STANDARD, detector.detectedOrder)
        assertEquals(16, flushOutcome.events.size)
        for (i in 0 until 16) {
            assertEquals(
                BridgeEvent.RangeStart(markerInFrames = i * 3 + 5, start = i * 3, end = i * 3 + 2),
                flushOutcome.events[i],
            )
        }

        // Invalid callbacks must NOT report buffered = true.
        val invalidDetector = RangeStartOrderDetector("Hello world")
        val invalidOutcome = invalidDetector.onRangeStartWithStatus(-1, 0, 5)
        assertEquals(emptyList<BridgeEvent.RangeStart>(), invalidOutcome.events)
        assertFalse(invalidOutcome.buffered)
    }

    @Test
    fun `UtteranceSession atomically orders onRangeStartAndEnqueue before flushAndEnqueueTerminal`() {
        // Direct ordering: ambiguous callbacks buffered, flushed before Done, post-Done ignored.
        val session = UtteranceSession(rawText = "Read this it works well.")
        val bufferedOutcome = session.onRangeStartAndEnqueue(10, 12, 18)
        assertTrue(bufferedOutcome.events.isEmpty())
        assertTrue(bufferedOutcome.buffered)
        assertTrue(session.queue.isEmpty())

        session.flushAndEnqueueTerminal(BridgeEvent.Done)
        val postTerminalOutcome = session.onRangeStartAndEnqueue(0, 4, 4800)
        assertTrue(postTerminalOutcome.events.isEmpty())
        assertFalse(postTerminalOutcome.buffered)

        val drained = mutableListOf<BridgeEvent>()
        session.queue.drainTo(drained)
        assertEquals(
            listOf(
                BridgeEvent.RangeStart(markerInFrames = 18, start = 10, end = 12),
                BridgeEvent.Done,
            ),
            drained,
        )

        // Concurrent race: RangeStart producer vs Done terminal flusher must never enqueue RangeStart after Done.
        val text = "word ".repeat(200)
        repeat(250) {
            val raceSession = UtteranceSession(rawText = text)
            val startGate = CountDownLatch(1)
            val tRange = Thread {
                startGate.await()
                for (w in 0 until 20) {
                    val s = w * 5
                    raceSession.onRangeStartAndEnqueue(s, s + 4, (w + 1) * 4800)
                }
            }
            val tDone = Thread {
                startGate.await()
                raceSession.flushAndEnqueueTerminal(BridgeEvent.Done)
            }
            tRange.start()
            tDone.start()
            startGate.countDown()
            tRange.join(5_000)
            tDone.join(5_000)

            val events = mutableListOf<BridgeEvent>()
            raceSession.queue.drainTo(events)
            val doneIndex = events.indexOf(BridgeEvent.Done)
            assertTrue("Expected Done in queue", doneIndex >= 0)
            for (i in (doneIndex + 1) until events.size) {
                assertFalse(
                    "RangeStart enqueued after Done: $events",
                    events[i] is BridgeEvent.RangeStart,
                )
            }
        }
    }

    @Test
    fun `driveSynthesisEvents flushes orderDetector events on cancel`() {
        val session = UtteranceSession(rawText = "Read this it works well.")
        val queue = session.queue
        queue.offer(BridgeEvent.RangeStart(markerInFrames = 100, start = 0, end = 4))
        queue.offer(BridgeEvent.BeginSynthesis(24_000, AudioFormat.ENCODING_PCM_16BIT, 1))
        // Ambiguous callback buffered inside orderDetector
        assertTrue(session.onRangeStartAndEnqueue(10, 12, 18).buffered)

        var checkCount = 0
        val sink = RecordingSink(maxBufferSize = 8192)
        GoogleTtsPcmBridge.driveSynthesisEvents(
            queue = queue,
            sink = sink,
            isCancelled = {
                // Allow RangeStart + BeginSynthesis to be processed, then cancel before Done arrives
                checkCount++ >= 2
            },
            onCancelEngine = {},
            flushOrderDetector = { session.flushOrderDetector() },
        )

        assertEquals(
            listOf(
                Triple(100, 0, 4),
                Triple(18, 10, 12),
            ),
            sink.rangeStarts,
        )
        assertEquals(1, sink.doneCount)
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

        // Case 2: shutdown flips during Attempt 1 synthesizeToFile -> driveSynthesisEvents stops immediately, Attempt 2 blocked, ERROR_SERVICE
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
            isShutdown = { shutdownTriggered.get() },
            onFallbackWarning = {},
        )

        assertEquals(1, attemptCount2.get())
        assertEquals(0, shutdownSink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_SERVICE), shutdownSink.errors)

        // Case 3: shutdown/stopGeneration flips after Attempt 1 pre-start error is polled -> Attempt 2 blocked
        val postErrorSessions = ConcurrentHashMap<String, UtteranceSession>()
        val postErrorSink = RecordingSink(maxBufferSize = 8)
        val attemptCount3 = AtomicInteger(0)
        var activePostErrorSession: UtteranceSession? = null
        val postErrorEngine = FakeBridgeTtsHandle(
            id = "post-error-shutdown",
            onSynthesize = { _, _, utteranceId, map ->
                attemptCount3.incrementAndGet()
                val session = map[utteranceId]!!
                activePostErrorSession = session
                session.queue.offer(BridgeEvent.Error(TextToSpeech.ERROR_INVALID_REQUEST))
                TextToSpeech.SUCCESS
            },
        ).also {
            it.boundVoice = "en-us-x-star02-local"
            it.sessionsRef = postErrorSessions
        }

        GoogleTtsPcmBridge.synthesizeWithFallback(
            rawText = "Hello. World.",
            matchedVoiceName = "en-us-x-star02-local",
            normalizedRate = 1.0f,
            normalizedPitch = 1.0f,
            useTextProto = true,
            sink = postErrorSink,
            initialHandle = postErrorEngine,
            initialVoiceBound = true,
            activeUtterances = postErrorSessions,
            ensureHandle = { postErrorEngine },
            invalidateHandle = {},
            createTempFile = { File.createTempFile("bridge_post_error_", ".wav") },
            isStopOrShutdown = { activePostErrorSession?.queue?.isEmpty() == true },
            onFallbackWarning = {},
        )

        assertEquals(1, attemptCount3.get())
        assertEquals(0, postErrorSink.doneCount)
        assertEquals(listOf(TextToSpeech.ERROR_INVALID_REQUEST), postErrorSink.errors)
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
