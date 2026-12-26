package app.videodownloader

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

object Unpack {
    /** yt-dlp ships as a "#!" line followed by a zip. */
    fun ytdlp(from: InputStream, to: File) = from.buffered(1 shl 16).use { input ->
        while (true) { val b = input.read(); if (b < 0) throw IOException("Damaged engine file"); if (b == '\n'.code) break }
        val root = to.canonicalPath + File.separator
        val zip = ZipInputStream(input)
        var count = 0
        while (true) {
            val e = zip.nextEntry ?: break
            val f = File(to, e.name)
            if (!f.canonicalPath.startsWith(root)) throw IOException("Bad path in engine file")
            if (e.isDirectory) f.mkdirs() else { f.parentFile!!.mkdirs(); f.outputStream().use { zip.copyTo(it) }; count++ }
        }
        if (count == 0 || !File(to, "__main__.py").isFile) throw IOException("Damaged engine file")
    }
}
