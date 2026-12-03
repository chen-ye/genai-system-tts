package io.github.chenye.genaitts.tts

import android.media.AudioFormat
import android.speech.tts.TextToSpeech
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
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
        var doneCount = 0
        val errors = mutableListOf<Int>()

        override fun start(sampleRateInHz: Int, audioFormat: Int, channelCount: Int): Int {
            startCount++
            lastSampleRate = sampleRateInHz
            lastFormat = audioFormat
            lastChannels = channelCount
            return TextToSpeech.SUCCESS
        }

        override fun audioAvailable(buffer: ByteArray, offset: Int, length: Int): Int {
            chunks += buffer.copyOfRange(offset, offset + length)
            return audioReturnCode
        }

        override fun done(): Int {
            doneCount++
            return TextToSpeech.SUCCESS
        }

        override fun error(errorCode: Int) {
            errors += errorCode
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
}
