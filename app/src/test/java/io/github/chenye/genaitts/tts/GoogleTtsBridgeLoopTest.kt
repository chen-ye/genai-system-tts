package io.github.chenye.genaitts.tts

import android.media.AudioFormat
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue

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
        val fullPcm = ByteArray(15) { (it + 1).toByte() }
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
            assertEquals(true, sink.chunks.all { it.size <= 4 })
        } finally {
            wavFile.delete()
        }
    }

    @Test
    fun `zero onAudioAvailable plus valid non-44-byte WAV tempFile starts from fmt and streams full PCM`() {
        val fullPcm = ByteArray(11) { (it + 10).toByte() }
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
            assertEquals(true, sink.chunks.all { it.size <= 4 })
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

    private fun intLe(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
