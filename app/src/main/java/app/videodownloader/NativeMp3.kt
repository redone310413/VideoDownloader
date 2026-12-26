package app.videodownloader

import java.io.IOException
import java.io.OutputStream

/** Takes 16-bit interleaved sound and writes MP3. */
interface Mp3Piece {
    fun write(pcm: ShortArray, frames: Int)
    /** Writes what is left and frees the encoder. */
    fun finish()
}

/** The LAME encoder in native code (see the native folder). */
class NativeMp3(rate: Int, private val ch: Int, kbps: Int, private val out: OutputStream) : Mp3Piece {
    private var handle = open(rate, ch, kbps).also { if (it == 0L) throw IOException("MP3 is not possible for this sound format") }
    private var buf = ByteArray(32768)

    override fun write(pcm: ShortArray, frames: Int) {
        if (buf.size < frames * 2 + 8192) buf = ByteArray(frames * 2 + 8192)
        emit(encode(handle, pcm, frames, ch, buf))
    }

    override fun finish() { try { emit(flush(handle, buf)) } finally { close(handle); handle = 0 } }

    private fun emit(n: Int) { if (n < 0) throw IOException("MP3 conversion failed ($n)"); out.write(buf, 0, n) }

    private external fun open(rate: Int, ch: Int, kbps: Int): Long
    private external fun encode(h: Long, pcm: ShortArray, frames: Int, ch: Int, out: ByteArray): Int
    private external fun flush(h: Long, out: ByteArray): Int
    private external fun close(h: Long)

    private companion object { init { System.loadLibrary("mp3") } }
}
