package app.videodownloader

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.ServerSocket
import java.util.concurrent.atomic.*
import kotlin.concurrent.thread
import kotlin.random.Random

class CoreTest {
    private val yt = javaClass.getResource("/yt.json")!!.readText()

    /** Small web server. Drops the connection midway through some requests when [flaky]. */
    private fun serve(data: ByteArray, ranges: Boolean, flaky: Boolean, peak: AtomicInteger = AtomicInteger(), refuseAfter: Int = 0): ServerSocket {
        val ss = ServerSocket(0); val used = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>(); val active = AtomicInteger(); val n = AtomicInteger()
        thread(isDaemon = true) { while (!ss.isClosed) { val s = try { ss.accept() } catch (e: IOException) { break }
            thread(isDaemon = true) { try { s.use {
                val lines = generateSequence(s.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
                val r = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter("bytes=")?.split("-")
                val a = if (ranges && r != null) r[0].toInt() else 0
                val b = if (ranges && r != null) r[1].toInt() + 1 else data.size
                val o = s.getOutputStream()
                val path = lines.first().split(" ")[1]
                if (refuseAfter > 0 && used.getOrPut(path) { AtomicInteger() }.incrementAndGet() > refuseAfter) { o.write("HTTP/1.1 403 No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return@use }
                o.write((if (ranges && r != null) "HTTP/1.1 206 P\r\nContent-Range: bytes $a-${b - 1}/${data.size}\r\n" else "HTTP/1.1 200 OK\r\n").toByteArray())
                o.write("Content-Length: ${b - a}\r\nConnection: close\r\n\r\n".toByteArray())
                peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                if (b - a > 1) Thread.sleep(30)
                active.decrementAndGet() // before replying: the client may start its next request the moment it has the data
                    o.write(data, a, if (flaky && n.incrementAndGet() % 3 == 0) (b - a) / 2 else b - a)
            } } catch (_: IOException) {} } } }
        return ss
    }

    private fun roundTrip(ranges: Boolean, flaky: Boolean, peak: AtomicInteger = AtomicInteger()) {
        val data = Random(1).nextBytes(3_000_001)
        val f = File.createTempFile("vdl", null); val got = AtomicLong()
        serve(data, ranges, flaky, peak).use {
            RandomAccessFile(f, "rw").use { r -> Downloader(AtomicBoolean(), 6, 100_000).fetch(Stream("http://127.0.0.1:${it.localPort}/", emptyMap(), 0), Disk(r.channel, r.channel), 7) { n -> got.addAndGet(n) } }
        }
        assertArrayEquals(data, f.readBytes().drop(7).toByteArray()); assertEquals(data.size.toLong(), got.get()); f.delete()
    }

    @Test fun parallelDownloadIsExact() { repeat(8) { val p = AtomicInteger(); roundTrip(true, false, p); assertTrue("peak $p", p.get() in 3..6) } }
    @Test fun recoversFromDroppedConnections() = roundTrip(true, true)
    @Test fun worksWithoutRangeSupport() = roundTrip(false, false)

    /** Each link works for only 9 requests, like YouTube cutting a link off; fresh links must finish the file. */
    @Test fun refusedLinkIsRenewed() {
        val data = Random(4).nextBytes(3_000_001); val f = File.createTempFile("vdl", null); var links = 1
        serve(data, true, false, refuseAfter = 9).use { srv ->
            fun link(n: Int) = Stream("http://127.0.0.1:${srv.localPort}/$n", emptyMap(), 0)
            RandomAccessFile(f, "rw").use { d -> Downloader(AtomicBoolean(), 6, 100_000).fetchRenewing(link(0), Disk(d.channel, d.channel), 5, Part(), { links++; link(it) }) {} }
        }
        assertArrayEquals(data, f.readBytes().drop(5).toByteArray()); assertTrue("links $links", links in 4..6); f.delete()
    }

    /** Stops partway, saves the state as text like the app does, then continues without downloading anything twice. */
    @Test fun pauseAndContinue() {
        val data = Random(3).nextBytes(3_000_001); val f = File.createTempFile("vdl", null)
        serve(data, true, true).use { srv ->
            val s = Stream("http://127.0.0.1:${srv.localPort}/", emptyMap(), 0)
            val stop = AtomicBoolean(); val got = AtomicLong(); val r = Resume("x")
            RandomAccessFile(f, "rw").use { d ->
                try { Downloader(stop, 4, 100_000).fetch(s, Disk(d.channel, d.channel), 5, r.video) { n -> if (got.addAndGet(n) > 1_000_000) stop.set(true) }; fail() } catch (_: Cancelled) {}
            }
            val r2 = Resume.from(r.toJson()); val saved = r2.saved(); assertTrue("saved $saved", saved in 300_000..2_900_000)
            val more = AtomicLong()
            RandomAccessFile(f, "rw").use { d -> Downloader(AtomicBoolean(), 4, 100_000).fetch(s, Disk(d.channel, d.channel), 5, r2.video) { n -> more.addAndGet(n) } }
            assertArrayEquals(data, f.readBytes().drop(5).toByteArray()); assertEquals(data.size - saved, more.get())
            r2.video.total = 99
            RandomAccessFile(f, "rw").use { d -> try { Downloader(AtomicBoolean()).fetch(s, Disk(d.channel, d.channel), 5, r2.video) {}; fail() } catch (_: Changed) {} }
        }
        f.delete()
    }

    @Test fun cancelStops() {
        serve(ByteArray(3_000_000), true, false).use {
            try { RandomAccessFile(File.createTempFile("vdl", null), "rw").use { r -> Downloader(AtomicBoolean(true)).fetch(Stream("http://127.0.0.1:${it.localPort}/", emptyMap(), 0), Disk(r.channel, r.channel), 0) {} }; fail() }
            catch (_: Cancelled) {}
        }
    }

    @Test fun youtubeQualities() {
        val m = Formats.parse(yt, 33)
        m.options.forEach { println("${it.label}  ${it.ext}  ${it.bytes / 1_000_000} MB  audio=${it.audio != null}") }
        val labels = m.options.map { it.label }
        for (q in listOf("4K", "2K", "1080p", "720p", "480p", "MP3 320 kbps", "MP3 128 kbps", "MP3 64 kbps")) assertTrue(q, q in labels)
        assertEquals("mp4", m.options.first { it.label == "4K" }.ext)
        m.options.first { it.label == "1080p" }.let { assertEquals("mp4", it.ext); assertNotNull(it.audio) }
        assertTrue(m.options.any { it.label == "M4A original (129 kbps)" })
        assertFalse("4K needs Android 10", Formats.parse(yt, 26).options.any { it.label == "4K" })
    }

    @Test fun postWithUnknownCodecsAndPlaylistWrapper() {
        val m = Formats.parse("""{"entries":[{"title":"","duration":10,"formats":[
            {"format_id":"sd","ext":"mp4","protocol":"https","url":"https://x/sd"},
            {"format_id":"hd","ext":"mp4","protocol":"https","url":"https://x/hd","cookies":"a=b; Domain=.x; Path=/; Secure"}]}]}""", 33)
        assertEquals(listOf("HD", "Standard", "M4A original", "MP3 320 kbps", "MP3 128 kbps", "MP3 64 kbps"), m.options.map { it.label })
        assertEquals("a=b", m.options[0].video!!.headers["Cookie"])
    }

    @Test fun qualityNames() {
        assertEquals(1080, Formats.quality(1080.0, 1920.0)); assertEquals(1080, Formats.quality(1920.0, 800.0))
        assertEquals(1080, Formats.quality(1080.0, 1080.0)); assertEquals(720, Formats.quality(1280.0, 720.0))
    }

    @Test fun mp3HasRightBitrateLengthAndVolume() {
        for (ch in 1..2) for (k in intArrayOf(64, 128, 320)) {
            val rate = 44100; val secs = 10; val o = ByteArrayOutputStream()
            val pcm = ShortArray(4096 * ch)
            val t0 = System.nanoTime(); val e = Mp3Encoder(rate, ch, k, o); var done = 0
            while (done < rate * secs) {
                for (i in 0 until 4096) for (c in 0 until ch) pcm[i * ch + c] = (12000 * Math.sin((done + i) * 2 * Math.PI * 440 / rate)).toInt().toShort()
                e.write(pcm, 4096, ch); done += 4096
            }
            e.finish(); val ms = (System.nanoTime() - t0) / 1_000_000
            val b = o.toByteArray()
            assertEquals(0xFF, b[0].toInt() and 0xFF); assertEquals(0xFB, b[1].toInt() and 0xFF)
            assertEquals(k * 125.0 * secs, b.size.toDouble(), k * 125.0 * 0.3)
            println("MP3 ${ch}ch $k kbps: ${b.size} bytes, ${secs * 1000 / maxOf(ms, 1)}x realtime")
            if (ch == 2 && k == 128) File(System.getProperty("java.io.tmpdir"), "vd-test.mp3").writeBytes(b)
        }
    }

    /** Joins real YouTube files; the results are checked with ffmpeg afterwards. Needs fresh links in LIVE_JSON. */
    @Test fun liveJoin() {
        val path = System.getenv("LIVE_JSON"); org.junit.Assume.assumeTrue(path != null)
        val fs = org.json.JSONObject(File(path).readText()).getJSONArray("formats")
        fun stream(id: String) = (0 until fs.length()).map { fs.getJSONObject(it) }.first { it.getString("format_id") == id }.let { o ->
            val h = o.getJSONObject("http_headers"); Stream(o.getString("url"), h.keys().asSequence().associateWith { h.getString(it) }, 0) }
        val dir = File("build/join"); dir.mkdirs()
        val audio = stream("140")
        fun save(name: String, v: Stream?) {
            val f = File(dir, name); f.delete()
            RandomAccessFile(f, "rw").use { r -> val d = Disk(r.channel, r.channel); val dl = Downloader(AtomicBoolean())
                val vl = if (v != null) dl.fetch(v, d, Join.HEAD) {} else 0; val al = dl.fetch(audio, d, Join.HEAD + vl) {}
                val t = System.nanoTime(); Join.finish(d, vl, al); println("JOIN $name ${f.length() / 1_000_000} MB in ${(System.nanoTime() - t) / 1_000_000} ms") }
        }
        for (id in listOf("134", "243", "396")) { save("$id.mp4", stream(id))
            RandomAccessFile(File(dir, "$id.src"), "rw").use { Downloader(AtomicBoolean()).fetch(stream(id), Disk(it.channel, it.channel), 0) {} } }
        save("140.m4a", null)
        RandomAccessFile(File(dir, "140.src"), "rw").use { Downloader(AtomicBoolean()).fetch(audio, Disk(it.channel, it.channel), 0) {} }
    }

    @Test fun timeLeftFollowsRecentSpeed() {
        val p = Pace()
        assertEquals(0L, p.speed(0, 0)); assertEquals(0L, p.speed(500, 900_000))
        for (t in 1..20) p.speed(t * 1000L, t * 1_000_000L)
        assertEquals(1_000_000L, p.speed(21_000, 21_000_000))
        var last = 0L; for (t in 22..40) last = p.speed(t * 1000L, 21_000_000L + (t - 21) * 100_000L) // the connection gets ten times slower
        assertEquals(100_000L, last)
        assertEquals("", timeLeft(5, 0)); assertEquals("", timeLeft(0, 5)); assertEquals("a few sec left", timeLeft(900, 100))
        assertEquals("25 sec left", timeLeft(2_300, 100)); assertEquals("60 sec left", timeLeft(5_900, 100)); assertEquals("1 min left", timeLeft(6_100, 100))
        assertEquals("2 min left", timeLeft(12_000, 100)); assertEquals("1 h 5 min left", timeLeft(390_000, 100))
    }

    @Test fun updateChoosesVersionAndApk() {
        assertTrue(Updater.newer("v0.10", "0.9")); assertTrue(Updater.newer("0.4.1", "0.4")); assertFalse(Updater.newer("v0.4", "0.4")); assertFalse(Updater.newer("0.3", "0.4"))
        val j = """{"tag_name":"v0.5","body":"Faster","assets":[{"name":"notes.txt","browser_download_url":"n"},
            {"name":"VideoDownloader-arm64.apk","size":9,"digest":"sha256:ab","browser_download_url":"a"},{"name":"VideoDownloader-older-phones.apk","size":8,"browser_download_url":"o"}]}"""
        Updater.parse(j, true)!!.run { assertEquals("0.5", version); assertEquals("a", url); assertEquals("ab", sha256) }
        Updater.parse(j, false)!!.run { assertEquals("o", url); assertEquals(null, sha256) }
        assertEquals(null, Updater.parse("""{"tag_name":"v1","assets":[]}""", true))
    }

    /** Pieces fetched on the workers must give exactly the same file as streaming the sound in order. */
    @Test fun parallelRunMatchesStreaming() {
        val n = 44100 * 21 + 333; val r = Random(6); val pcm = ShortArray(n * 2) { (9000 * Math.sin(it * 0.01) + r.nextInt(-2000, 2000)).toInt().toShort() }
        fun enc(o: OutputStream) = Mp3Parallel(44100, 2, 128, o, 3) { Mp3Encoder(44100, 2, 128, it, true) }
        val a = ByteArrayOutputStream(); enc(a).run { write(pcm, n, 2); finish() }
        val b = ByteArrayOutputStream(); enc(b).run(n.toLong(), { s, c -> pcm.copyOfRange(s.toInt() * 2, minOf(n, s.toInt() + c) * 2) }) {}
        assertArrayEquals(a.toByteArray(), b.toByteArray())
    }

    /** The parallel encoder must give one clean, continuous tone, the same every time. */
    @Test fun parallelMp3IsSeamless() {
        for (rate in intArrayOf(44100, 22050)) {
            val secs = 33
            fun make(threads: Int): ByteArray { val o = ByteArrayOutputStream(); val e = Mp3Parallel(rate, 2, 128, o, threads) { Mp3Encoder(rate, 2, 128, it, true) }; val pcm = ShortArray(2048); var done = 0
                while (done < rate * secs) { for (i in 0 until 1024) { val v = (12000 * Math.sin((done + i) * 2 * Math.PI * 440 / rate)).toInt().toShort(); pcm[i * 2] = v; pcm[i * 2 + 1] = v }; e.write(pcm, 1024, 2); done += 1024 }
                e.finish(); return o.toByteArray() }
            val a = make(1); assertArrayEquals("same result with any number of cores", a, make(6))
            assertEquals(16000.0 * secs, a.size.toDouble(), 2000.0)
            File("build/seam-$rate.mp3").writeBytes(a)
        }
        val r = Random(5); val pcm = ShortArray(8192) { (r.nextInt(-9000, 9000)).toShort() }
        for (n in intArrayOf(1, 4)) { val t = System.nanoTime(); val e = Mp3Parallel(44100, 2, 128, OutputStream.nullOutputStream(), n) { Mp3Encoder(44100, 2, 128, it, true) }; repeat(44100 * 300 / 4096) { e.write(pcm, 4096, 2) }; e.finish()
            println("PARALLEL $n thread(s): ${300_000 / ((System.nanoTime() - t) / 1_000_000)}x realtime") }
    }

    @Test fun mp3SpeedWarm() {
        val r = Random(2); val pcm = ShortArray(4096 * 2)
        for (i in pcm.indices) pcm[i] = (8000 * Math.sin(i / 2 * 0.05) + r.nextInt(-3000, 3000)).toInt().toShort()
        val e = Mp3Encoder(44100, 2, 128, OutputStream.nullOutputStream())
        fun run(secs: Int): Long { val t = System.nanoTime(); repeat(44100 * secs / 4096) { e.write(pcm, 4096, 2) }; return (System.nanoTime() - t) / 1_000_000 }
        run(60); val ms = run(120)
        println("WARM MP3 128 kbps: ${120_000 / maxOf(ms, 1)}x realtime")
    }
}
