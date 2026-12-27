package app.videodownloader

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** The panel that slides up from the Share button: Video/Audio tabs, quality list, Download. */
class ShareActivity : Activity() {
    private lateinit var media: Media
    private var link = ""
    private var shown = emptyList<Option>()
    private var picked = 0
    @Volatile private var reading = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.sheet)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM)
        val found = Regex("https?://\\S+").find(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())?.value
        if (found == null) { problem("No link was shared."); return }
        link = found
        Engine.remembered(found)?.let { show(it); picture(it.thumb); return }

        findViewById<TextView>(R.id.title).text = "Getting video details…"
        status("Starting…")
        reading = true
        var previewed = false
        thread {
            try {
                Preview.youtube(found)?.let { (title, thumb) ->
                    ui { if (!this::media.isInitialized) findViewById<TextView>(R.id.title).text = title }
                    previewed = true
                    picture(Preview.picture(thumb))
                }
            } catch (e: Exception) { Log.w("VideoDownloader", "no preview", e) }
        }
        thread {
            try {
                val m = Engine.read(applicationContext, found) { ui { status(it) } }
                ui { show(m) }
                if (!previewed) picture(m.thumb)
            } catch (e: Throwable) {
                Log.e("VideoDownloader", "read failed", e)
                ui { problem(Engine.explain(e)) }
            }
            reading = false
        }
    }

    private fun ui(f: () -> Unit) = runOnUiThread { if (!isDestroyed) f() }
    private fun status(s: String) { findViewById<TextView>(R.id.status).text = s }

    private fun picture(url: String?) {
        if (url != null) thread { try { picture(Preview.picture(url)) } catch (_: Exception) {} }
    }

    internal fun picture(bmp: Bitmap?) {
        if (bmp != null) ui {
            findViewById<ImageView>(R.id.thumb).run { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(bmp) }
        }
    }

    private fun problem(text: String) {
        findViewById<View>(R.id.spin).visibility = View.GONE
        findViewById<View>(R.id.choices).visibility = View.GONE
        findViewById<View>(R.id.wait).visibility = View.VISIBLE
        status(text)
    }

    internal fun show(m: Media) {
        media = m
        findViewById<View>(R.id.wait).visibility = View.GONE
        findViewById<View>(R.id.choices).visibility = View.VISIBLE
        findViewById<TextView>(R.id.title).text = m.title
        val list = findViewById<ListView>(R.id.options)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, i, _ -> pick(i) }
        val kind = findViewById<RadioGroup>(R.id.kind)
        kind.setOnCheckedChangeListener { _, id -> tab(id == R.id.kind_video) }
        val hasVideo = m.options.any { it.isVideo }
        if (hasVideo) tab(true) else kind.check(R.id.kind_audio)
        findViewById<RadioButton>(R.id.kind_video).isEnabled = hasVideo
        findViewById<RadioButton>(R.id.kind_audio).isEnabled = m.options.any { !it.isVideo }
        findViewById<Button>(R.id.download).setOnClickListener { download() }
    }

    private fun prefs() = getSharedPreferences("choice", MODE_PRIVATE)

    /** Starts on the quality used last time, otherwise 720p or original audio. */
    private fun tab(video: Boolean) {
        shown = media.options.filter { it.isVideo == video }
        val fixed = Prefs(this).run { if (video) videoQuality else audioFormat }
        val want = if (fixed != "last") fixed else prefs().getString(if (video) "video" else "audio", null)?.let { if (it.startsWith("MP3")) "mp3" else it }
        var i = shown.indexOfFirst { key(it) == want }
        // Not offered for this video: take the next lower quality.
        if (i < 0 && video && want != null) i = shown.indexOfFirst { height(it.label) in 1..height(want) }
        if (i < 0 && video) i = shown.indexOfFirst { it.label == "720p" }
        val list = findViewById<ListView>(R.id.options)
        // Same height for both tabs, so the Download button never jumps.
        val rows = maxOf(media.options.count { it.isVideo }, media.options.count { !it.isVideo }).coerceAtMost(5)
        list.layoutParams = list.layoutParams.apply { height = (rows * 56 * resources.displayMetrics.density).toInt() }
        pick(i.coerceAtLeast(0))
        list.setSelection((picked - 2).coerceAtLeast(0))
    }

    private fun height(label: String) = when (label) { "8K" -> 4320; "4K" -> 2160; "2K" -> 1440; else -> label.removeSuffix("p").toIntOrNull() ?: 0 }

    private fun key(o: Option) = when { o.ext == "mp3" -> "mp3"; o.label.startsWith("M4A original") -> "m4a"; else -> o.label }

    private fun pick(i: Int) {
        picked = i
        adapter.notifyDataSetChanged()
        val o = shown.getOrNull(i) ?: return
        findViewById<Button>(R.id.download).text = "Download ${o.label.substringBefore(" (")}" + if (o.bytes > 0) "  ·  ${size(o.bytes)}" else ""
    }

    private fun note(o: Option) = when {
        o.label.startsWith("M4A original") -> "Best sound, fastest"
        o.ext == "m4a" -> "Smaller original, less detail"
        o.mp3Kbps > 0 -> "Converted to match the original sound"
        o.ext == "mp3" -> "Straight from the site"
        o.label == "8K" || o.label == "4K" -> "Ultra HD, needs a powerful phone"
        o.label == "2K" -> "Quad HD"
        o.label == "1080p" -> "Full HD"
        o.label == "720p" -> "HD, good for most phones"
        o.label == "480p" -> "Saves data"
        o.label == "HD" || o.label == "Standard" -> o.ext.uppercase()
        else -> "Small file"
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(p: Int) = shown[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, old: View?, parent: ViewGroup): View {
            val v = old ?: layoutInflater.inflate(R.layout.option, parent, false)
            val o = shown[p]
            v.findViewById<RadioButton>(R.id.radio).isChecked = p == picked
            v.findViewById<TextView>(R.id.name).text = o.label
            v.findViewById<TextView>(R.id.note).text = note(o)
            v.findViewById<TextView>(R.id.bytes).text = if (o.bytes > 0) size(o.bytes) else ""
            return v
        }
    }

    private fun download() {
        val need = when {
            Build.VERSION.SDK_INT < 29 -> Manifest.permission.WRITE_EXTERNAL_STORAGE
            Build.VERSION.SDK_INT >= 33 -> Manifest.permission.POST_NOTIFICATIONS
            else -> null
        }
        if (need == null || checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED) go() else requestPermissions(arrayOf(need), 1)
    }

    private fun go() {
        val o = shown.getOrNull(picked) ?: return
        prefs().edit().putString(if (o.isVideo) "video" else "audio", key(o)).apply()
        DownloadService.start(applicationContext, media.title, link, o)
        if (!Prefs(this).popupStart || !Prefs(this).progress) Toast.makeText(applicationContext, "Download started", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (r.isEmpty()) return // the question was interrupted
        // Notifications are optional; storage on old phones is not.
        if (Build.VERSION.SDK_INT >= 29 || r[0] == PackageManager.PERMISSION_GRANTED) go()
        else problem("Storage permission is needed to save files.")
    }

    override fun onDestroy() {
        if (reading) thread { Engine.stop() }
        super.onDestroy()
    }
}
