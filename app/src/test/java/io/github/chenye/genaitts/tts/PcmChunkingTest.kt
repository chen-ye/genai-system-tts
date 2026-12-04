package io.github.chenye.genaitts.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmChunkingTest {
    @Test
    fun `splits oversized buffer into chunks not exceeding maxBufferSize`() {
        val pcm = ByteArray(10) { it.toByte() }
        val emitted = mutableListOf<ByteArray>()

        val result = GoogleTtsPcmBridge.streamPcmToCallback(
            audio = pcm,
            maxBufferSize = 4,
            isCancelled = { false },
            writeChunk = { buf, offset, len ->
                assertEquals(true, len <= 4)
                emitted += buf.copyOfRange(offset, offset + len)
                TextToSpeech.SUCCESS
            },
        )

        assertEquals(TextToSpeech.SUCCESS, result)
        assertEquals(3, emitted.size)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), emitted[0])
        assertArrayEquals(byteArrayOf(4, 5, 6, 7), emitted[1])
        assertArrayEquals(byteArrayOf(8, 9), emitted[2])
    }

    @Test
    fun `empty buffer succeeds without emitting chunks`() {
        var calls = 0
        val result = GoogleTtsPcmBridge.streamPcmToCallback(
            audio = ByteArray(0),
            maxBufferSize = 4096,
            isCancelled = { false },
            writeChunk = { _, _, _ ->
                calls++
                TextToSpeech.SUCCESS
            },
        )

        assertEquals(TextToSpeech.SUCCESS, result)
        assertEquals(0, calls)
    }

    @Test
    fun `stops immediately when callback returns non-SUCCESS`() {
        val pcm = ByteArray(12) { it.toByte() }
        var calls = 0

        val result = GoogleTtsPcmBridge.streamPcmToCallback(
            audio = pcm,
            maxBufferSize = 4,
            isCancelled = { false },
            writeChunk = { _, _, _ ->
                calls++
                if (calls == 2) TextToSpeech.ERROR else TextToSpeech.SUCCESS
            },
        )

        assertEquals(TextToSpeech.ERROR, result)
        assertEquals(2, calls)
    }

    @Test
    fun `stops immediately when cancelled mid-stream`() {
        val pcm = ByteArray(12) { it.toByte() }
        var calls = 0

        val result = GoogleTtsPcmBridge.streamPcmToCallback(
            audio = pcm,
            maxBufferSize = 4,
            isCancelled = { calls >= 1 },
            writeChunk = { _, _, _ ->
                calls++
                TextToSpeech.SUCCESS
            },
        )

        assertEquals(TextToSpeech.STOPPED, result)
        assertEquals(1, calls)
    }

    @Test
    fun `PcmFrameAligner carries odd trailing bytes across chunks for 2-byte and 4-byte frames`() {
        val aligner2 = PcmFrameAligner(initialBytesPerFrame = 2)
        val emitted2 = mutableListOf<ByteArray>()
        assertEquals(
            TextToSpeech.SUCCESS,
            aligner2.streamAligned(
                audio = byteArrayOf(1, 2, 3),
                maxBufferSize = 4,
                isCancelled = { false },
                writeChunk = { buf, off, len ->
                    assertEquals(0, len % 2)
                    emitted2 += buf.copyOfRange(off, off + len)
                    TextToSpeech.SUCCESS
                },
            ),
        )
        assertEquals(1, aligner2.pendingByteCount())
        assertEquals(
            TextToSpeech.SUCCESS,
            aligner2.streamAligned(
                audio = byteArrayOf(4, 5, 6, 7, 8),
                maxBufferSize = 4,
                isCancelled = { false },
                writeChunk = { buf, off, len ->
                    assertEquals(0, len % 2)
                    emitted2 += buf.copyOfRange(off, off + len)
                    TextToSpeech.SUCCESS
                },
            ),
        )
        assertEquals(0, aligner2.pendingByteCount())
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
            emitted2.flatMap { it.toList() }.toByteArray(),
        )

        val aligner4 = PcmFrameAligner(initialBytesPerFrame = 4)
        val emitted4 = mutableListOf<ByteArray>()
        aligner4.streamAligned(byteArrayOf(10, 11), maxBufferSize = 4, isCancelled = { false }) { buf, off, len ->
            assertEquals(0, len % 4)
            emitted4 += buf.copyOfRange(off, off + len)
            TextToSpeech.SUCCESS
        }
        aligner4.streamAligned(byteArrayOf(12), maxBufferSize = 4, isCancelled = { false }) { buf, off, len ->
            assertEquals(0, len % 4)
            emitted4 += buf.copyOfRange(off, off + len)
            TextToSpeech.SUCCESS
        }
        aligner4.streamAligned(byteArrayOf(13, 14, 15, 16, 17), maxBufferSize = 4, isCancelled = { false }) { buf, off, len ->
            assertEquals(0, len % 4)
            emitted4 += buf.copyOfRange(off, off + len)
            TextToSpeech.SUCCESS
        }
        assertEquals(0, aligner4.pendingByteCount())
        assertArrayEquals(
            byteArrayOf(10, 11, 12, 13, 14, 15, 16, 17),
            emitted4.flatMap { it.toList() }.toByteArray(),
        )
    }
}
