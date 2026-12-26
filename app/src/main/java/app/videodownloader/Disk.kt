package app.videodownloader

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** The output file. Several connections can write to different places at once. */
class Disk(private val r: FileChannel, private val w: FileChannel) {
    fun write(b: ByteArray, len: Int, at: Long) {
        val buf = ByteBuffer.wrap(b, 0, len)
        var p = at
        while (buf.hasRemaining()) p += w.write(buf, p)
    }

    /** Reads up to [len] bytes; fewer only at the end of the file. */
    fun read(b: ByteArray, len: Int, at: Long): Int {
        val buf = ByteBuffer.wrap(b, 0, len)
        while (buf.hasRemaining()) if (r.read(buf, at + buf.position()) < 0) break
        return buf.position()
    }

    fun bytes(at: Long, len: Int) = ByteArray(len).also { if (read(it, len, at) != len) throw EOFException() }
}
