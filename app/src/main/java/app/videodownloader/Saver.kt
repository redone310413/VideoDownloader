package app.videodownloader

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Writes the finished file straight into the phone's Movies or Music folder. */
class Saver(private val c: Context, title: String, private val ext: String, video: Boolean, reopen: String? = null) {
    private val mime = when (ext) { "mp4" -> "video/mp4"; "webm" -> "video/webm"; "m4a" -> "audio/mp4"; else -> "audio/mpeg" }
    private val name = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().trim('.').take(80).ifBlank { "Video" }
    private val folder = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
    private val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    private var uri: Uri? = null
    private var file: File? = null

    /** Address of the unfinished file, for continuing later. */
    val address get() = (uri ?: Uri.fromFile(file!!)).toString()

    init {
        val old = reopen?.let { Uri.parse(it) }
        if (old != null) {
            if (old.scheme == "file") file = File(old.path!!) else uri = old
        } else if (Build.VERSION.SDK_INT >= 29) {
            uri = c.contentResolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.$ext")
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/VideoDownloader")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: throw IOException("Could not create the file")
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(folder), "VideoDownloader")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Storage permission is needed")
            var f = File(dir, "$name.$ext"); var n = 1
            while (f.exists()) f = File(dir, "$name (${n++}).$ext")
            file = f
        }
    }

    /** Direct access for writing from several connections at once. */
    fun disk(work: (Disk) -> Unit) {
        val u = uri
        if (u == null) return RandomAccessFile(file!!, "rw").use { work(Disk(it.channel, it.channel)) }
        c.contentResolver.openFileDescriptor(u, "rw")!!.use { p ->
            work(Disk(FileInputStream(p.fileDescriptor).channel, FileOutputStream(p.fileDescriptor).channel))
        }
    }

    fun mux(work: (MediaMuxer) -> Unit) {
        val u = uri
        if (u != null) c.contentResolver.openFileDescriptor(u, "rw")!!.use { work(MediaTools.muxer(null, it.fileDescriptor, ext)) }
        else work(MediaTools.muxer(file!!.path, null, ext))
    }

    fun stream(work: (OutputStream) -> Unit) {
        val o = uri?.let { c.contentResolver.openOutputStream(it) } ?: FileOutputStream(file!!)
        o.buffered(1 shl 16).use(work)
    }

    /** Makes the file visible to other apps; returns its address and size. */
    fun commit(): Pair<String, Long> {
        val u = uri
        if (u != null) {
            c.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return u.toString() to c.contentResolver.openFileDescriptor(u, "r")!!.use { it.statSize }
        }
        val f = file!!
        var found: Uri? = null
        val latch = CountDownLatch(1)
        MediaScannerConnection.scanFile(c, arrayOf(f.path), arrayOf(mime)) { _, x -> found = x; latch.countDown() }
        latch.await(10, TimeUnit.SECONDS)
        return (found ?: Uri.fromFile(f)).toString() to f.length()
    }

    fun discard() {
        try { uri?.let { c.contentResolver.delete(it, null, null) }; file?.delete() } catch (_: Exception) {}
    }

    companion object {
        fun exists(c: Context, address: String): Boolean {
            val u = Uri.parse(address)
            if (u.scheme == "file") return File(u.path!!).isFile
            return try { c.contentResolver.openFileDescriptor(u, "rw")!!.close(); true } catch (_: Exception) { false }
        }

        /** Once: 2K and 4K videos saved by version 0.4.1 and older played without sound. */
        fun repairSound(c: Context) {
            val p = c.getSharedPreferences("choice", Context.MODE_PRIVATE)
            if (p.getBoolean("sound_repaired", false)) return
            var n = 0
            for (i in Store.list(true, "")) if (i.state == Store.DONE && i.uri != null) try {
                val fixed = { r: java.nio.channels.FileChannel, w: java.nio.channels.FileChannel -> if (Join.repair(Disk(r, w))) n++ }
                val u = Uri.parse(i.uri)
                if (u.scheme == "file") RandomAccessFile(File(u.path!!), "rw").use { fixed(it.channel, it.channel) }
                else c.contentResolver.openFileDescriptor(u, "rw")!!.use { fixed(FileInputStream(it.fileDescriptor).channel, FileOutputStream(it.fileDescriptor).channel) }
            } catch (e: Exception) { android.util.Log.w("VideoDownloader", "could not check ${i.id}", e) }
            android.util.Log.i("VideoDownloader", "sound repaired in $n videos")
            p.edit().putBoolean("sound_repaired", true).apply()
        }

        /** Deletes partial files left behind if the phone or app was stopped during a download. */
        fun removeUnfinished(c: Context) {
            if (Build.VERSION.SDK_INT < 30) return
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "owner_package_name=?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(c.packageName))
            }
            val keep = Store.unfinished().mapNotNull { Resume.from(it.resume).file }.toSet()
            for (from in listOf(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)) try {
                c.contentResolver.query(from, arrayOf("_id"), args, null)?.use {
                    while (it.moveToNext()) {
                        val u = ContentUris.withAppendedId(from, it.getLong(0))
                        if (u.toString() !in keep) c.contentResolver.delete(u, null, null)
                    }
                }
            } catch (e: Exception) { Log.w("VideoDownloader", "clean-up failed", e) }
        }
    }
}
