package app.videodownloader

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Updates the app from its GitHub releases. The release tag is the version ("v0.4") and it carries
 * the two APKs plus update.json, which describes them. (GitHub's own API refuses phones that share
 * a busy internet address.) Android asks the user before installing, and accepts only
 * an APK signed with the same key as this one.
 */
object Updater {
    class Release(val version: String, val url: String, val size: Long, val sha256: String?, val notes: String)

    private const val DAY = 24 * 3600_000L
    @Volatile private var busy = false

    fun newer(a: String, b: String): Boolean {
        fun parts(s: String) = s.trim().trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    /** Null when the release has no APK for this kind of phone. */
    fun parse(json: String, arm64: Boolean): Release? {
        val o = JSONObject(json)
        val files = o.optJSONArray("assets") ?: return null
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val name = f.getString("name")
            if (name.endsWith(".apk") && name.contains("arm64") == arm64) return Release(o.getString("tag_name").trimStart('v', 'V'), f.getString("browser_download_url"),
                f.optLong("size"), f.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"), o.optString("body").trim().take(600))
        }
        return null
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15000; readTimeout = 20000; setRequestProperty("User-Agent", "VideoDownloader")
    }

    private fun current(c: Context) = c.packageManager.getPackageInfo(c.packageName, 0).versionName.orEmpty()
    private fun file(c: Context) = File(c.cacheDir, "update.apk")

    /** [asked]: the user tapped "Check for updates", so also say when there is nothing new. */
    fun check(a: Activity, asked: Boolean) {
        val p = a.getSharedPreferences("update", Context.MODE_PRIVATE)
        if (!asked && (!Prefs(a).autoUpdate || System.currentTimeMillis() - p.getLong("checked", 0) < DAY)) return
        if (busy) return
        busy = true
        val c = a.applicationContext
        fun ui(f: () -> Unit) = a.runOnUiThread { if (!a.isFinishing && !a.isDestroyed) f() }
        fun say(s: String) { if (asked) ui { Toast.makeText(c, s, Toast.LENGTH_LONG).show() } }
        thread {
            try {
                val con = open(c.getString(R.string.update_url))
                val text = try {
                    if (con.responseCode == 404) null else con.inputStream.use { it.readBytes().decodeToString() }
                } finally { con.disconnect() }
                val r = text?.let { parse(it, Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")) }
                p.edit().putLong("checked", System.currentTimeMillis()).apply()
                if (r == null || !newer(r.version, current(c))) { file(c).delete(); say("You have the latest version"); return@thread }
                val metered = (c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
                if (metered && !complete(c, r)) ui {
                    offer(a, r, "Download and install") { Toast.makeText(c, "Downloading update…", Toast.LENGTH_LONG).show(); thread { fetchAndInstall(c, r) } }
                } else {
                    say("Downloading version ${r.version}…")
                    fetch(c, r)
                    ui { offer(a, r, "Install") { thread { fetchAndInstall(c, r) } } }
                }
            } catch (e: Exception) {
                Log.w("VideoDownloader", "update check failed", e)
                say("Could not check for updates. Try again later.")
            } finally { busy = false }
        }
    }

    private fun offer(a: Activity, r: Release, button: String, go: () -> Unit) {
        // Installing closes the app, which would interrupt a running download.
        val running = Store.list(null, "").any { it.state == Store.RUNNING }
        val text = "Version ${r.version} is available (${size(r.size)})." + (if (r.notes.isEmpty()) "" else "\n\n${r.notes}") +
            if (running) "\n\nA download is still running. Installing will pause it." else ""
        AlertDialog.Builder(a).setTitle("Update available").setMessage(text).setNegativeButton("Later", null).setPositiveButton(button) { _, _ -> go() }.show()
    }

    private fun hash(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(65536); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private fun complete(c: Context, r: Release) = file(c).let { it.length() == r.size && r.sha256 != null && hash(it) == r.sha256 }

    private fun fetch(c: Context, r: Release) {
        if (complete(c, r)) return
        val f = file(c)
        val con = open(r.url)
        try { con.inputStream.use { s -> f.outputStream().use { s.copyTo(it, 65536) } } } finally { con.disconnect() }
        if (f.length() != r.size || r.sha256 != null && hash(f) != r.sha256) { f.delete(); throw IOException("The update arrived damaged") }
        if (c.packageManager.getPackageArchiveInfo(f.path, 0)?.packageName != c.packageName) { f.delete(); throw IOException("This is not an update for this app") }
    }

    private fun fetchAndInstall(c: Context, r: Release) {
        try {
            fetch(c, r)
            val installer = c.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(c.packageName) }
            installer.openSession(installer.createSession(params)).use { s ->
                s.openWrite("app", 0, file(c).length()).use { o -> file(c).inputStream().use { it.copyTo(o, 65536) }; s.fsync(o) }
                val i = Intent(c, UpdateReceiver::class.java)
                // The system fills in its answer, so this one has to be changeable.
                s.commit(PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0).intentSender)
            }
        } catch (e: Exception) {
            Log.w("VideoDownloader", "update failed", e)
            android.os.Handler(c.mainLooper).post { Toast.makeText(c, "Update failed: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }
}

/** Receives the installer's answer; the first one is normally "ask the user". Not reachable by other apps. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            c.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED)
            Toast.makeText(c, "Update failed: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}", Toast.LENGTH_LONG).show()
    }
}
