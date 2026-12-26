package app.videodownloader

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads AAC straight from a downloaded MP4 and decodes any stretch of it, on any thread.
 * Android's own reader hands over every 23 ms of sound separately, which takes most of the time.
 */
class Aac private constructor(private val file: Disk, private val t: Join.Frames) {
    var rate = 0; private set
    var channels = 0; private set
    private var perFrame = 0
    val total get() = t.sizes.size.toLong() * perFrame

    private fun probe(): Boolean {
        val n = minOf(12, t.sizes.size)
        val info = IntArray(3)
        decode(t.config, load(0, n), t.sizes.copyOf(n), 0, 0, 0, null, info)
        rate = info[0]; channels = info[1]; perFrame = info[2]
        return rate in 8000..48000 && channels in 1..2 && perFrame in 960..2048
    }

    private fun load(from: Int, to: Int): ByteArray {
        val out = ByteArray((from until to).sumOf { t.sizes[it] })
        var p = 0
        var i = from
        while (i < to) { // neighbouring frames are read together
            var j = i; var len = 0
            while (j < to && t.offsets[j] == t.offsets[i] + len) len += t.sizes[j++]
            file.bytes(t.offsets[i], len).copyInto(out, p)
            p += len; i = j
        }
        return out
    }

    /** Interleaved samples for [count] positions from [start]; shorter at the end of the sound. */
    fun pcm(start: Long, count: Int): ShortArray {
        val first = (start / perFrame).toInt()
        val last = minOf(t.sizes.size.toLong(), (start + count + perFrame - 1) / perFrame).toInt()
        val warm = minOf(first, 4) // frames build on the ones before them
        val all = ShortArray((last - first) * perFrame * channels)
        val n = decode(t.config, load(first - warm, last), t.sizes.copyOfRange(first - warm, last), warm, perFrame, channels, all, null)
        if (n < 0) throw java.io.IOException("Audio could not be read ($n)")
        val from = (start - first.toLong() * perFrame).toInt()
        return all.copyOfRange(from * channels, minOf(from + count, n) * channels)
    }

    private external fun decode(asc: ByteArray, data: ByteArray, sizes: IntArray, skip: Int, perFrame: Int, channels: Int, out: ShortArray?, info: IntArray?): Int

    companion object {
        init { System.loadLibrary("mp3") }

        /** Null when the file is not plain AAC from a streaming site; Android's decoder then takes over. */
        fun <T> use(f: File, work: (Aac) -> T): T? = RandomAccessFile(f, "r").use { r ->
            val d = Disk(r.channel, r.channel)
            val t = try { Join.aac(d, r.length()) } catch (_: Exception) { null } ?: return null
            val a = Aac(d, t)
            if (a.probe()) work(a) else null
        }
    }
}
