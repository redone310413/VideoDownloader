package app.videodownloader

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** History gallery: All / Videos / Audio tabs, search, tap to play, long press for more. */
class MainActivity : Activity() {
    private var items = emptyList<Item>()
    private var category: Boolean? = null
    private var search = ""
    private val thumbs = Thumbs()

    private val listener: (Boolean) -> Unit = { list -> if (list) reload() else adapter.notifyDataSetChanged() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.main)
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.emptyView = findViewById(R.id.empty)
        list.setOnItemClickListener { _, _, i, _ -> tap(items[i]) }
        list.setOnItemLongClickListener { _, _, i, _ -> menu(items[i]); true }
        findViewById<RadioGroup>(R.id.tabs).setOnCheckedChangeListener { _, id ->
            category = when (id) { R.id.tab_video -> true; R.id.tab_audio -> false; else -> null }
            reload()
        }
        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) { search = s.toString(); reload() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        findViewById<View>(R.id.add).setOnClickListener { paste() }
        findViewById<View>(R.id.more).setOnClickListener { v ->
            PopupMenu(this, v).apply {
                menu.add(0, 3, 1, "Check for updates")
                menu.add(0, 1, 2, "Update engine")
                menu.add(0, 2, 0, "Settings")
                setOnMenuItemClickListener {
                    when (it.itemId) { 1 -> update(); 3 -> Updater.check(this@MainActivity, true); else -> startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
                    true
                }
            }.show()
        }
        Updater.check(this, false)
        thread { try { Engine.warmUp(applicationContext) } catch (e: Throwable) { Log.w("VideoDownloader", "warm-up failed", e) } }
    }

    private fun update() {
        Toast.makeText(this, "Checking…", Toast.LENGTH_SHORT).show()
        thread {
            val r = try { Engine.update(applicationContext) } catch (e: Throwable) { "Update failed: ${Engine.explain(e)}" }
            runOnUiThread { Toast.makeText(applicationContext, r, Toast.LENGTH_LONG).show() }
        }
    }

    /** Opens a copied link straight away; otherwise asks for one. */
    private fun paste() {
        val copied = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (copied.contains("http")) { read(copied); return }
        val box = EditText(this).apply { hint = "https://…"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        AlertDialog.Builder(this).setTitle("Paste a video link").setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ -> if (box.text.contains("http")) read(box.text.toString()) }.show()
    }

    override fun onStart() { super.onStart(); Store.listeners += listener; reload() }
    override fun onStop() { Store.listeners -= listener; super.onStop() }
    override fun onDestroy() { thumbs.close(); super.onDestroy() }

    private fun reload() {
        items = Store.list(category, search)
        findViewById<TextView>(R.id.empty).text = if (search.isNotBlank()) "Nothing found for \"$search\""
            else "No downloads yet.\n\nOpen YouTube, Instagram or Facebook, tap Share, and choose Video Downloader.\n\nOr copy a link and tap +"
        adapter.notifyDataSetChanged()
    }

    private fun read(link: String) = startActivity(Intent(this, ShareActivity::class.java).putExtra(Intent.EXTRA_TEXT, link))

    private fun tap(i: Item) = when (i.state) {
        Store.DONE -> try { startActivity(Open.intent(this, i.id, i.title, i.isVideo, Uri.parse(i.uri))) }
            catch (e: ActivityNotFoundException) { startActivity(Open.inside(this, i.id, i.title, i.isVideo, Uri.parse(i.uri))) }
        Store.FAILED -> read(i.link)
        Store.PAUSED -> DownloadService.resume(applicationContext, i)
        else -> menu(i)
    }

    private fun menu(i: Item) {
        val b = AlertDialog.Builder(this).setTitle(i.title)
        when (i.state) {
            Store.RUNNING -> b.setItems(arrayOf("Pause", "Cancel download")) { _, w -> if (w == 0) DownloadService.pause(i.id) else DownloadService.cancel(i.id) }
            Store.PAUSED -> b.setItems(arrayOf("Continue", "Cancel and delete")) { _, w -> if (w == 0) tap(i) else DownloadService.discard(applicationContext, i) }
            Store.FAILED -> b.setItems(arrayOf("Try again", "Remove from history")) { _, w -> if (w == 0) read(i.link) else Store.remove(i.id) }
            else -> b.setItems(arrayOf("Play", "Share", "Download another quality", "Delete file")) { _, w ->
                when (w) {
                    0 -> tap(i)
                    1 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(if (i.isVideo) "video/*" else "audio/*")
                        .putExtra(Intent.EXTRA_STREAM, Uri.parse(i.uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                    2 -> read(i.link)
                    else -> AlertDialog.Builder(this).setMessage("Delete \"${i.title}\" from this phone?")
                        .setNegativeButton("Keep", null).setPositiveButton("Delete") { _, _ -> delete(i) }.show()
                }
            }
        }
        b.show()
    }

    private fun delete(i: Item) {
        if (AudioService.live?.item?.id == i.id) stopService(Intent(this, AudioService::class.java))
        try { contentResolver.delete(Uri.parse(i.uri), null, null); Notes.clear(this, i.id); Store.remove(i.id) }
        catch (e: Exception) { Toast.makeText(this, "Could not delete the file", Toast.LENGTH_LONG).show() }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = items[p].id
        override fun hasStableIds() = true
        override fun getView(p: Int, old: View?, parent: ViewGroup): View {
            val v = old ?: layoutInflater.inflate(R.layout.row, parent, false)
            val i = items[p]
            val live = Store.progress[i.id]
            v.findViewById<TextView>(R.id.title).text = i.title
            v.findViewById<TextView>(R.id.info).text = i.quality + " · " + when (i.state) {
                Store.DONE -> "${size(i.bytes)} · ${DateUtils.getRelativeTimeSpanString(i.time)}"
                Store.FAILED -> "Failed: ${i.error}. Tap to try again"
                Store.PAUSED -> (if (i.error == null) "Paused" else i.error) + ". Tap to continue"
                else -> live?.text ?: "Waiting…"
            }
            v.findViewById<ProgressBar>(R.id.bar).run {
                visibility = if (i.state == Store.RUNNING) View.VISIBLE else View.GONE
                progress = live?.permille ?: 0
            }
            v.findViewById<ImageButton>(R.id.more).run {
                setImageResource(when (i.state) { Store.RUNNING -> R.drawable.ic_pause_red; Store.PAUSED -> R.drawable.ic_play_red; else -> R.drawable.ic_more })
                contentDescription = when (i.state) { Store.RUNNING -> "Pause"; Store.PAUSED -> "Continue"; else -> "Options" }
                setOnClickListener { when (i.state) { Store.RUNNING -> DownloadService.pause(i.id); Store.PAUSED -> tap(i); else -> menu(i) } }
            }
            thumbs.show(v.findViewById(R.id.thumb), i)
            return v
        }
    }

    /** Loads small previews off the main thread and keeps only a few MB in memory. */
    private inner class Thumbs {
        private val pool = Executors.newSingleThreadExecutor()
        private val cache = object : LruCache<Long, Bitmap>((Runtime.getRuntime().maxMemory() / 16).toInt()) {
            override fun sizeOf(k: Long, b: Bitmap) = b.byteCount
        }

        fun show(v: ImageView, i: Item) {
            val hit = cache.get(i.id)
            if (hit != null) { v.tag = i.id; v.scaleType = ImageView.ScaleType.CENTER_CROP; v.setImageBitmap(hit); return }
            val key = "${i.id}/${i.state}"
            if (v.tag == key) return // already showing the icon or loading
            v.tag = key
            v.scaleType = ImageView.ScaleType.CENTER
            v.setImageResource(if (i.isVideo) R.drawable.ic_video else R.drawable.ic_audio)
            if (!i.isVideo || i.state != Store.DONE) return
            pool.execute {
                val bmp = try { load(Uri.parse(i.uri)) } catch (_: Throwable) { null } ?: return@execute
                runOnUiThread {
                    cache.put(i.id, bmp)
                    if (v.tag == key) { v.tag = i.id; v.scaleType = ImageView.ScaleType.CENTER_CROP; v.setImageBitmap(bmp) }
                }
            }
        }

        private fun load(u: Uri): Bitmap? {
            if (Build.VERSION.SDK_INT >= 29) return contentResolver.loadThumbnail(u, Size(320, 180), null)
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(this@MainActivity, u)
                val f = r.getFrameAtTime(1_000_000) ?: return null
                return Bitmap.createScaledBitmap(f, 320, maxOf(1, 320 * f.height / f.width), true)
            } finally { r.release() }
        }

        fun close() { pool.shutdownNow() }
    }
}
