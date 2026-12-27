package app.videodownloader

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Instant merge. The video and audio are downloaded straight into the final MP4, one after
 * the other. This only reads where each frame is and appends an index, so no media data is
 * copied: a 1 GB video takes about as long as a small one.
 *
 * Understands YouTube-style fragmented MP4 (H.264, AV1, AAC) and WebM (VP9).
 */
object Join {
    class Unsupported(m: String) : IOException(m)

    private val FTYP = box("ftyp") { str("isom"); writeInt(0x200); str("isom"); str("iso2"); str("mp41") }
    /** Media data starts here. */
    val HEAD = FTYP.size + 16L

    private class Ints { var a = IntArray(4096); var n = 0
        fun add(v: Int) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v } }
    private class Longs { var a = LongArray(4096); var n = 0
        fun add(v: Long) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v } }

    private class Track(val video: Boolean) {
        var timescale = 0
        var stsd = ByteArray(0)
        var shape = ByteArray(44) // matrix, width and height as stored in tkhd
        var mediaTime = 0L
        val sizes = Ints(); val durations = Ints(); val shifts = Ints(); val keys = Ints()
        val chunks = Longs(); val perChunk = Ints()
        var shifted = false
        var total = 0L
        fun sample(size: Int, duration: Int, shift: Int, key: Boolean) {
            sizes.add(size); durations.add(duration); shifts.add(shift)
            if (shift != 0) shifted = true
            if (key) keys.add(sizes.n)
            total += duration
        }
    }

    private const val WEBM = 0x1A45DFA3L
    /** Same length, so the WebM can still be read, but no player recognises it. */
    private const val HIDDEN = 0x1A45DFA4L

    /**
     * Android looks for a WebM header anywhere in the first 1024 bytes. If it finds the one left
     * inside our MP4, it opens the file as a WebM with only the picture, so there is no sound.
     */
    private fun hideWebm(d: Disk) { if (u32(d.bytes(HEAD, 4), 0) == WEBM) d.write(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA4.toByte()), 4, HEAD) }

    /** Gives sound back to files saved by version 0.4.1 and older. True when the file needed it. */
    fun repair(d: Disk): Boolean {
        val h = d.bytes(0, HEAD.toInt() + 4)
        if (!h.copyOf(FTYP.size).contentEquals(FTYP) || u32(h, HEAD.toInt()) != WEBM) return false
        hideWebm(d)
        return true
    }

    fun finish(d: Disk, videoLen: Long, audioLen: Long) {
        val tracks = ArrayList<Track>()
        if (videoLen > 0) tracks += read(d, HEAD, videoLen, true)
        if (audioLen > 0) tracks += read(d, HEAD + videoLen, audioLen, false)
        val end = HEAD + videoLen + audioLen
        val moov = moov(tracks)
        d.write(moov, moov.size, end)
        val head = ByteArrayOutputStream()
        head.write(FTYP)
        DataOutputStream(head).run { writeInt(1); writeBytes("mdat"); writeLong(end - FTYP.size) }
        d.write(head.toByteArray(), head.size(), 0)
        if (videoLen > 0) hideWebm(d)
    }

    /** Position and size of every AAC frame, plus the decoder settings. */
    class Frames(val offsets: LongArray, val sizes: IntArray, val config: ByteArray)

    fun aac(d: Disk, len: Long): Frames? {
        val t = read(d, 0, len, false)
        val offsets = LongArray(t.sizes.n)
        var i = 0
        for (c in 0 until t.chunks.n) { var p = t.chunks.a[c]; repeat(t.perChunk.a[c]) { offsets[i] = p; p += t.sizes.a[i++] } }
        return Frames(offsets, t.sizes.a.copyOf(t.sizes.n), aacConfig(t.stsd) ?: return null)
    }

    /** The decoder settings are the innermost descriptor (tag 5) of the esds box. */
    private fun aacConfig(b: ByteArray): ByteArray? {
        var p = (0..b.size - 4).firstOrNull { name(b, it) == "esds" } ?: return null
        p += 8 // name, version, flags
        while (p < b.size) {
            val tag = b[p++].toInt()
            var len = 0
            do { val x = b[p++].toInt(); len = (len shl 7) or (x and 127) } while (x and 128 != 0)
            when (tag) { 3 -> p += 3; 4 -> { if (b[p].toInt() != 0x40) return null; p += 13 }; 5 -> return b.copyOfRange(p, p + len); else -> p += len }
        }
        return null
    }

    private fun read(d: Disk, at: Long, len: Long, video: Boolean): Track {
        val t = Track(video)
        if (u32(d.bytes(at, 4), 0).let { it == WEBM || it == HIDDEN }) webm(d, at, at + len, t) else mp4(d, at, at + len, t)
        if (t.sizes.n == 0 || t.stsd.isEmpty() || t.timescale <= 0) throw Unsupported("No frames found")
        return t
    }

    // ---------------------------------------------------------------- fragmented MP4

    private fun u32(b: ByteArray, i: Int) = (b[i].toLong() and 255 shl 24) or (b[i + 1].toLong() and 255 shl 16) or (b[i + 2].toLong() and 255 shl 8) or (b[i + 3].toLong() and 255)
    private fun i32(b: ByteArray, i: Int) = u32(b, i).toInt()
    private fun u64(b: ByteArray, i: Int) = (u32(b, i) shl 32) or u32(b, i + 4)
    private fun name(b: ByteArray, i: Int) = String(b, i, 4, Charsets.ISO_8859_1)

    /** Calls [f] with (type, content start, content end) for each box between [from] and [to]. */
    private inline fun boxes(b: ByteArray, from: Int, to: Int, f: (String, Int, Int) -> Unit) {
        var p = from
        while (p + 8 <= to) {
            val n = u32(b, p)
            if (n < 8 || p + n > to) throw Unsupported("Unexpected box")
            f(name(b, p + 4), p + 8, (p + n).toInt())
            p += n.toInt()
        }
    }

    private fun mp4(d: Disk, base: Long, end: Long, t: Track) {
        var defDuration = 0; var defSize = 0; var defFlags = 0
        var p = base
        while (p + 8 <= end) {
            val h = d.bytes(p, 8)
            var n = u32(h, 0)
            var header = 8
            if (n == 1L) { n = u64(d.bytes(p + 8, 8), 0); header = 16 }
            if (n == 0L) n = end - p
            if (n < header || p + n > end) throw Unsupported("Unexpected box size")
            val type = name(h, 4)
            if (type == "moov" || type == "moof") {
                if (n > 32 shl 20) throw Unsupported("Index too large")
                val b = d.bytes(p, n.toInt())
                if (type == "moov") boxes(b, header, b.size) { k, s, e ->
                    if (k == "trak") trak(b, s, e, t)
                    if (k == "mvex") boxes(b, s, e) { k2, s2, _ ->
                        if (k2 == "trex") { defDuration = i32(b, s2 + 12); defSize = i32(b, s2 + 16); defFlags = i32(b, s2 + 20) }
                    }
                } else boxes(b, header, b.size) { k, s, e -> if (k == "traf") traf(b, s, e, p, base, t, defDuration, defSize, defFlags) }
            }
            p += n
        }
    }

    private fun trak(b: ByteArray, s: Int, e: Int, t: Track) {
        if (t.stsd.isNotEmpty()) throw Unsupported("More than one track")
        boxes(b, s, e) { k, a, z -> when (k) {
            "tkhd" -> t.shape = b.copyOfRange(z - 44, z)
            "edts" -> boxes(b, a, z) { k2, a2, _ -> if (k2 == "elst") {
                val v1 = b[a2].toInt() == 1
                for (i in 0 until i32(b, a2 + 4)) {
                    val q = a2 + 8 + i * (if (v1) 20 else 12)
                    val m = if (v1) u64(b, q + 8) else i32(b, q + 4).toLong()
                    if (m >= 0) { t.mediaTime = m; break }
                }
            } }
            "mdia" -> boxes(b, a, z) { k2, a2, z2 ->
                if (k2 == "mdhd") t.timescale = i32(b, a2 + if (b[a2].toInt() == 1) 20 else 12)
                if (k2 == "minf") boxes(b, a2, z2) { k3, a3, z3 -> if (k3 == "stbl") boxes(b, a3, z3) { k4, a4, z4 ->
                    if (k4 == "stsd") t.stsd = b.copyOfRange(a4 - 8, z4)
                } }
            }
        } }
    }

    private fun traf(b: ByteArray, s: Int, e: Int, moof: Long, base: Long, t: Track, dd: Int, ds: Int, df: Int) {
        var duration = dd; var size = ds; var flags = df
        var origin = moof
        var next = -1L
        boxes(b, s, e) { k, a, _ ->
            if (k == "tfhd") {
                val f = i32(b, a) and 0xFFFFFF
                var q = a + 8
                if (f and 1 != 0) { origin = base + u64(b, q); q += 8 }
                if (f and 2 != 0) q += 4
                if (f and 8 != 0) { duration = i32(b, q); q += 4 }
                if (f and 16 != 0) { size = i32(b, q); q += 4 }
                if (f and 32 != 0) flags = i32(b, q)
            }
            if (k == "trun") {
                val f = i32(b, a) and 0xFFFFFF
                val count = i32(b, a + 4)
                var q = a + 8
                var at = if (next >= 0) next else origin
                if (f and 1 != 0) { at = origin + i32(b, q); q += 4 }
                var first = -1
                if (f and 4 != 0) { first = i32(b, q); q += 4 }
                if (count > 0) { t.chunks.add(at); t.perChunk.add(count) }
                for (i in 0 until count) {
                    var du = duration; var si = size; var fl = if (i == 0 && f and 4 != 0) first else flags; var sh = 0
                    if (f and 0x100 != 0) { du = i32(b, q); q += 4 }
                    if (f and 0x200 != 0) { si = i32(b, q); q += 4 }
                    if (f and 0x400 != 0) { fl = i32(b, q); q += 4 }
                    if (f and 0x800 != 0) { sh = i32(b, q); q += 4 }
                    t.sample(si, du, sh, fl and 0x10000 == 0)
                    at += si
                }
                next = at
            }
        }
    }

    // ---------------------------------------------------------------- WebM (VP9)

    /** Small read window, so stepping over large frames costs one short read each. */
    private class Ebml(val d: Disk, val end: Long) {
        private val b = ByteArray(2048); private var from = -1L; private var n = 0
        var p = 0L
        fun byte(): Int {
            if (p < from || p >= from + n) { from = p; n = d.read(b, minOf(b.size.toLong(), end - p).toInt(), p); if (n <= 0) throw Unsupported("Cut short") }
            return b[(p++ - from).toInt()].toInt() and 255
        }
        fun id(): Int { val f = byte(); var v = f; var m = 0x80; while (m != 0 && f and m == 0) { v = (v shl 8) or byte(); m = m shr 1 }; return v }
        fun size(): Long {
            val f = byte(); if (f == 0) throw Unsupported("Bad size")
            var m = 0x80; var extra = 0; while (f and m == 0) { m = m shr 1; extra++ }
            var v = (f and (m - 1)).toLong(); var ones = v == (m - 1).toLong()
            repeat(extra) { val x = byte(); if (x != 255) ones = false; v = (v shl 8) or x.toLong() }
            return if (ones) -1 else v
        }
        fun number(len: Long): Long { var v = 0L; repeat(len.toInt()) { v = (v shl 8) or byte().toLong() }; return v }
        inline fun each(to: Long, f: (Int, Long) -> Unit) {
            while (p < to) {
                val id = id(); var n = size()
                if (n < 0) { if (id == 0x18538067) n = to - p else throw Unsupported("Streaming WebM") }
                val stop = p + n
                if (stop > to) throw Unsupported("Unexpected element size")
                f(id, stop)
                p = stop
            }
        }
    }

    private fun webm(d: Disk, base: Long, end: Long, t: Track) {
        val x = Ebml(d, end); x.p = base
        var scale = 1_000_000L; var w = 0; var h = 0; var codec = ""
        val times = Longs()
        val key = Ints()
        fun block(stop: Long, clusterTime: Long, group: Boolean): Unit {
            x.size() // track number
            val time = clusterTime + x.number(2).toShort()
            val f = x.byte()
            if (f and 6 != 0) throw Unsupported("Laced frames")
            times.add(time); t.chunks.add(x.p); t.perChunk.add(1); t.sizes.add((stop - x.p).toInt())
            key.add(if (!group && f and 0x80 != 0) 1 else 0)
        }
        x.each(end) { id, stop -> if (id == 0x18538067) x.each(stop) { id1, stop1 -> when (id1) {
            0x1549A966 -> x.each(stop1) { i, s -> if (i == 0x2AD7B1) scale = x.number(s - x.p) }
            0x1654AE6B -> x.each(stop1) { i, s -> if (i == 0xAE) x.each(s) { i2, s2 ->
                if (i2 == 0x86) codec = String(d.bytes(x.p, (s2 - x.p).toInt()))
                if (i2 == 0xE0) x.each(s2) { i3, s3 -> if (i3 == 0xB0) w = x.number(s3 - x.p).toInt(); if (i3 == 0xBA) h = x.number(s3 - x.p).toInt() }
            } }
            0x1F43B675 -> {
                var clusterTime = 0L
                x.each(stop1) { i, s ->
                    if (i == 0xE7) clusterTime = x.number(s - x.p)
                    if (i == 0xA3) block(s, clusterTime, false)
                    if (i == 0xA0) {
                        var refers = false
                        x.each(s) { i2, s2 -> if (i2 == 0xA1) block(s2, clusterTime, true); if (i2 == 0xFB) refers = true }
                        if (!refers) key.a[key.n - 1] = 1
                    }
                }
            }
        } } }
        if (!t.video || codec.trimEnd('\u0000') != "V_VP9" || w == 0 || h == 0) throw Unsupported("Unsupported WebM: $codec")
        t.timescale = (1_000_000_000L / scale).toInt()
        val n = times.n
        var last = 1
        for (i in 0 until n) {
            if (i + 1 < n) last = (times.a[i + 1] - times.a[i]).toInt().coerceAtLeast(0)
            t.durations.add(last); t.shifts.add(0); t.total += last
            if (key.a[i] == 1) t.keys.add(i + 1)
        }
        t.shape = bytes { for (v in intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)) writeInt(v); writeInt(w shl 16); writeInt(h shl 16) }
        val rate = w.toLong() * h * n * t.timescale / maxOf(1, t.total)
        val level = when { rate <= 9_216_000 -> 21; rate <= 20_736_000 -> 30; rate <= 36_864_000 -> 31; rate <= 83_558_400 -> 40
            rate <= 160_432_128 -> 41; rate <= 311_951_360 -> 50; rate <= 588_251_136 -> 51; else -> 60 }
        t.stsd = box("stsd") {
            writeInt(0); writeInt(1)
            write(box("vp09") {
                writeInt(0); writeShort(0); writeShort(1) // reserved, data reference
                repeat(4) { writeInt(0) }
                writeShort(w); writeShort(h); writeInt(0x480000); writeInt(0x480000); writeInt(0); writeShort(1)
                write(ByteArray(32)); writeShort(24); writeShort(-1)
                write(box("vpcC") { writeInt(0x01000000); writeByte(0); writeByte(level); writeByte((8 shl 4) or (1 shl 1)); writeByte(1); writeByte(1); writeByte(1); writeShort(0) })
            })
        }
    }

    // ---------------------------------------------------------------- the index

    private fun DataOutputStream.str(s: String) = writeBytes(s)
    private inline fun bytes(f: DataOutputStream.() -> Unit): ByteArray { val o = ByteArrayOutputStream(); DataOutputStream(o).f(); return o.toByteArray() }
    private inline fun box(name: String, f: DataOutputStream.() -> Unit): ByteArray {
        val body = bytes(f)
        return bytes { writeInt(body.size + 8); str(name); write(body) }
    }

    /** Writes values as (how many in a row, value). */
    private fun DataOutputStream.runs(v: Ints) {
        val o = Ints()
        var i = 0
        while (i < v.n) { var j = i; while (j < v.n && v.a[j] == v.a[i]) j++; o.add(j - i); o.add(v.a[i]); i = j }
        writeInt(o.n / 2)
        for (k in 0 until o.n) writeInt(o.a[k])
    }

    private fun moov(tracks: List<Track>): ByteArray {
        fun ms(t: Track) = ((t.total - t.mediaTime).coerceAtLeast(0) * 1000 / t.timescale).toInt()
        return box("moov") {
            write(box("mvhd") {
                writeInt(0); writeInt(0); writeInt(0); writeInt(1000); writeInt(tracks.maxOf { ms(it) })
                writeInt(0x10000); writeShort(0x100); write(ByteArray(10))
                for (v in intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)) writeInt(v)
                write(ByteArray(24)); writeInt(tracks.size + 1)
            })
            tracks.forEachIndexed { i, t -> write(box("trak") {
                write(box("tkhd") {
                    writeInt(3); writeInt(0); writeInt(0); writeInt(i + 1); writeInt(0); writeInt(ms(t)); writeLong(0)
                    writeShort(0); writeShort(0); writeShort(if (t.video) 0 else 0x100); writeShort(0); write(t.shape)
                })
                if (t.mediaTime > 0) write(box("edts") { write(box("elst") {
                    writeInt(0x01000000); writeInt(1); writeLong(ms(t).toLong()); writeLong(t.mediaTime); writeInt(0x10000)
                }) })
                write(box("mdia") {
                    write(box("mdhd") { writeInt(0x01000000); writeLong(0); writeLong(0); writeInt(t.timescale); writeLong(t.total); writeShort(0x55C4); writeShort(0) })
                    write(box("hdlr") { writeInt(0); writeInt(0); str(if (t.video) "vide" else "soun"); write(ByteArray(12)); str(if (t.video) "Video" else "Sound"); writeByte(0) })
                    write(box("minf") {
                        if (t.video) write(box("vmhd") { writeInt(1); writeLong(0) }) else write(box("smhd") { writeLong(0) })
                        write(box("dinf") { write(box("dref") { writeInt(0); writeInt(1); write(box("url ") { writeInt(1) }) }) })
                        write(box("stbl") {
                            write(t.stsd)
                            write(box("stts") { writeInt(0); runs(t.durations) })
                            if (t.shifted) write(box("ctts") { writeInt(0x01000000); runs(t.shifts) })
                            if (t.keys.n < t.sizes.n) write(box("stss") { writeInt(0); writeInt(t.keys.n); for (k in 0 until t.keys.n) writeInt(t.keys.a[k]) })
                            write(box("stsc") {
                                val o = Ints()
                                for (c in 0 until t.perChunk.n) if (c == 0 || t.perChunk.a[c] != t.perChunk.a[c - 1]) { o.add(c + 1); o.add(t.perChunk.a[c]); o.add(1) }
                                writeInt(0); writeInt(o.n / 3); for (k in 0 until o.n) writeInt(o.a[k])
                            })
                            write(box("stsz") { writeInt(0); writeInt(0); writeInt(t.sizes.n); for (k in 0 until t.sizes.n) writeInt(t.sizes.a[k]) })
                            write(box("co64") { writeInt(0); writeInt(t.chunks.n); for (k in 0 until t.chunks.n) writeLong(t.chunks.a[k]) })
                        })
                    })
                })
            }) }
        }
    }
}
