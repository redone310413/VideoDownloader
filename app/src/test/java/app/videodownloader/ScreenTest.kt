package app.videodownloader

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.RadioGroup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** Opens the real screens without a phone, checks them and saves pictures to build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-xhdpi")
class ScreenTest {
    private fun shot(a: Activity, name: String) {
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        val v = a.window.decorView
        val b = Bitmap.createBitmap(maxOf(1, v.width), maxOf(1, v.height), Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File("build/screens").mkdirs()
        File("build/screens/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun sheet(name: String) {
        val a = Robolectric.buildActivity(ShareActivity::class.java, Intent()).setup().get()
        a.show(Formats.parse(javaClass.getResource("/yt.json")!!.readText(), 34))
        shot(a, "$name-video")
        assertTrue(a.findViewById<Button>(R.id.download).text.startsWith("Download 720p"))
        a.findViewById<RadioGroup>(R.id.kind).check(R.id.kind_audio)
        shot(a, "$name-audio")
        assertTrue(a.findViewById<Button>(R.id.download).text.startsWith("Download M4A"))
        val list = a.findViewById<ListView>(R.id.options)
        assertEquals(3, list.adapter.count)
        list.performItemClick(list, 2, 2)
        assertTrue(a.findViewById<Button>(R.id.download).text.startsWith("Download MP3 160"))
    }

    @Test fun sheetLight() = sheet("sheet-light")
    @Test @Config(qualifiers = "+night") fun sheetDark() = sheet("sheet-dark")

    @Test fun history() {
        val one = Store.add("Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film", "https://x", true, "720p")
        val two = Store.add("Calm piano music", "https://x", false, "MP3 128 kbps")
        Store.add("Street food tour", "https://x", true, "1080p").let { Store.report(it, Progress(420, "42% · 3.1 MB/s · 4 min left")) }
        Store.done(one, "content://media/1", 170_000_000); Store.done(two, "content://media/2", 4_200_000)
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shot(a, "main")
        val list = a.findViewById<ListView>(R.id.list)
        assertEquals(3, list.adapter.count)
        assertFalse("rows must be tappable", list.getChildAt(0).hasFocusable())
        a.findViewById<RadioGroup>(R.id.tabs).check(R.id.tab_audio); assertEquals(1, list.adapter.count)
        a.findViewById<RadioGroup>(R.id.tabs).check(R.id.tab_all)
        a.findViewById<android.widget.EditText>(R.id.search).setText("bunny film"); assertEquals(1, list.adapter.count)
    }

    @Test fun selectSeveral() {
        val ids = (1..3).map { n -> Store.add("Clip $n", "https://x", n != 2, "720p").also { Store.done(it, "content://media/$n", 5_000_000L * n) } }
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shot(a, "main-before-select")
        val list = a.findViewById<ListView>(R.id.list)
        fun text() = a.findViewById<android.widget.TextView>(R.id.sel_count).text.toString()
        fun seen(id: Int) = a.findViewById<View>(id).visibility == View.VISIBLE
        assertFalse(seen(R.id.bar_select))
        list.onItemLongClickListener!!.onItemLongClick(list, list.getChildAt(0), 0, 0)
        assertEquals("1 selected", text()); assertTrue(seen(R.id.bar_select)); assertFalse(seen(R.id.bar_title))
        list.performItemClick(list, 1, 1); assertEquals("2 selected", text())
        assertNull("tapping only selects", Shadows.shadowOf(a).nextStartedActivity)
        shot(a, "select")
        list.performItemClick(list, 1, 1); assertEquals("1 selected", text())
        a.findViewById<View>(R.id.sel_all).performClick(); assertEquals("3 selected", text())
        a.findViewById<RadioGroup>(R.id.tabs).check(R.id.tab_audio); assertEquals("hidden files are not selected", "1 selected", text())
        a.findViewById<RadioGroup>(R.id.tabs).check(R.id.tab_all)
        a.findViewById<View>(R.id.sel_all).performClick(); a.findViewById<View>(R.id.sel_share).performClick()
        @Suppress("DEPRECATION") val sent = Shadows.shadowOf(a).nextStartedActivity.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(3, sent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!.size); assertEquals("*/*", sent.type)
        assertFalse("sharing ends the selection", seen(R.id.bar_select))
        list.onItemLongClickListener!!.onItemLongClick(list, list.getChildAt(0), 0, 0)
        a.findViewById<View>(R.id.sel_delete).performClick()
        val box = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(Shadows.shadowOf(box).message.contains("Clip 3")); assertEquals("nothing deleted before confirming", 3, Store.list(null, "Clip").size)
        @Suppress("DEPRECATION") a.onBackPressed(); assertFalse(seen(R.id.bar_select)); assertFalse(a.isFinishing)
        ids.forEach { Store.remove(it) }
    }

    @Test fun player() {
        val i = Intent().setData(android.net.Uri.parse("content://media/1")).putExtra("title", "Big Buck Bunny 60fps 4K").putExtra("video", true)
        val a = Robolectric.buildActivity(PlayerActivity::class.java, i).setup().get()
        shot(a, "player")
        a.findViewById<View>(R.id.back).performClick()
        assertTrue("back button closes the player", a.isFinishing)
    }

    @Test fun notifications() {
        val c = org.robolectric.RuntimeEnvironment.getApplication()
        val m = c.getSystemService(android.app.NotificationManager::class.java)
        Notes.progress(c, 7, "Film", 300, "30%")
        val p = Shadows.shadowOf(m).getNotification(1007)
        assertEquals(listOf("Pause", "Cancel"), p.actions.map { it.title.toString() })
        assertEquals("pops up", android.app.NotificationManager.IMPORTANCE_HIGH, m.getNotificationChannel(p.channelId).importance)
        assertTrue("updates stay quiet", p.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        Notes.done(c, 7, "Film", true, "content://media/1", "720p")
        val d = Shadows.shadowOf(m).getNotification(1007)
        assertEquals(2, Shadows.shadowOf(d.contentIntent).savedIntents.size)
        assertEquals(PlayerActivity::class.java.name, Shadows.shadowOf(d.contentIntent).savedIntents[1].component!!.className)
        Notes.clear(c, 7); assertNull(Shadows.shadowOf(m).getNotification(1007))
    }

    @Test fun audioScreen() { shot(Robolectric.buildActivity(AudioActivity::class.java, Intent().putExtra("id", 5L).putExtra("title", "Calm piano music")).setup().get(), "audio") }

    @Test fun settingsAndTheirEffect() {
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shot(a, "settings")
        @Suppress("DEPRECATION") val p = android.preference.PreferenceManager.getDefaultSharedPreferences(a)
        p.edit().putString("video_quality", "1080p").putString("video_player", "other").putBoolean("popup_start", false).commit()
        val s = Robolectric.buildActivity(ShareActivity::class.java, Intent()).setup().get()
        s.show(Formats.parse(javaClass.getResource("/yt.json")!!.readText(), 34))
        assertTrue(s.findViewById<Button>(R.id.download).text.startsWith("Download 1080p"))
        val u = android.net.Uri.parse("content://media/1")
        assertEquals(Intent.ACTION_VIEW, Open.intent(a, 1, "x", true, u).action)
        assertEquals(AudioActivity::class.java.name, Open.intent(a, 1, "x", false, u).component!!.className)
        Notes.progress(a, 9, "Film", 300, "30%")
        val m = a.getSystemService(android.app.NotificationManager::class.java)
        assertEquals("no pop-up", android.app.NotificationManager.IMPORTANCE_LOW, m.getNotificationChannel(Shadows.shadowOf(m).getNotification(1009).channelId).importance)
    }

    @Test fun engineUnpacks() {
        val d = File("build/unpack-test"); d.deleteRecursively()
        for (abi in listOf("arm64-v8a", "armeabi-v7a")) {
            Python.unpack(File("src/main/jniLibs/$abi/python.zip.so").inputStream(), File(d, abi))
            for (f in listOf("libpython3.12.so.1.0", "libssl.so.3", "python312.zip")) assertTrue(f, File(d, "$abi/usr/lib/$f").length() > 100_000)
        }
        d.deleteRecursively()
        assertTrue("made from an official file", Python.fingerprint(File("src/main/res/raw/ytdlp"))!!.matches(Regex("[0-9a-f]{64}")))
        assertEquals(null, Python.fingerprint(File("src/main/AndroidManifest.xml")))
    }

    @Test fun oldMp3SettingStillWorks() {
        val a = org.robolectric.RuntimeEnvironment.getApplication()
        @Suppress("DEPRECATION") val p = android.preference.PreferenceManager.getDefaultSharedPreferences(a)
        p.edit().putString("audio_format", "MP3 320 kbps").commit()
        Prefs(a).migrate()
        assertEquals("mp3", Prefs(a).audioFormat)
        val s = Robolectric.buildActivity(ShareActivity::class.java, Intent()).setup().get()
        s.show(Formats.parse(javaClass.getResource("/yt.json")!!.readText(), 34))
        s.findViewById<RadioGroup>(R.id.kind).check(R.id.kind_audio)
        assertTrue(s.findViewById<Button>(R.id.download).text.startsWith("Download MP3 160"))
    }
}
