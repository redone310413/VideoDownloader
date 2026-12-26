package app.videodownloader

import android.app.Activity
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

/** Audio screen. The sound itself runs in [AudioService], so it continues after leaving. */
class AudioActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private lateinit var seek: SeekBar
    private lateinit var volume: SeekBar
    private var dragging = false
    private var id = -1L

    private val tick = object : Runnable { override fun run() { refresh(); main.postDelayed(this, 500) } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.audio)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC
        seek = findViewById(R.id.seek)
        volume = findViewById(R.id.volume)
        volume.max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        fun click(v: Int, f: () -> Unit) = findViewById<View>(v).setOnClickListener { f(); refresh() }
        click(R.id.back) { finish() }
        click(R.id.close) { stopService(Intent(this, AudioService::class.java)); finish() }
        click(R.id.open) {
            AudioService.live?.item?.let { x ->
                AudioService.live?.pause()
                try { startActivity(Intent.createChooser(Open.outside(this, Uri.parse(x.uri), false), "Open with")) }
                catch (e: Exception) { Toast.makeText(this, "No other player found", Toast.LENGTH_SHORT).show() }
            }
        }
        click(R.id.play) { AudioService.live?.toggle() ?: if (id >= 0) AudioService.play(this, id) else finish() }
        click(R.id.rew) { AudioService.live?.run { seek(position - 10_000) } }
        click(R.id.fwd) { AudioService.live?.run { seek(position + 10_000) } }
        click(R.id.prev) { AudioService.live?.skip(-1) }
        click(R.id.next) { AudioService.live?.skip(1) }
        click(R.id.speed) { AudioService.live?.run { changeSpeed(nextSpeed(speed)) } }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) findViewById<TextView>(R.id.now).text = clock(p) }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; AudioService.live?.seek(s.progress) }
        })
        volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) audio.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        if (b == null) start(intent) else id = b.getLong("id")
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); start(i) }

    private fun start(i: Intent) {
        val wanted = i.getLongExtra("id", -1)
        if (wanted < 0) { if (AudioService.live == null) finish(); return } // opened from the playing notification
        id = wanted
        findViewById<TextView>(R.id.title).text = i.getStringExtra("title")
        if (AudioService.live?.item?.id != id) AudioService.play(this, id) else AudioService.live?.resume()
    }

    private fun refresh() {
        val s = AudioService.live
        val x = s?.item
        findViewById<ImageButton>(R.id.play).setImageResource(if (s?.wanted == true) R.drawable.ic_pause else R.drawable.ic_play)
        volume.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (s == null || x == null) return
        id = x.id
        findViewById<TextView>(R.id.title).text = x.title
        findViewById<TextView>(R.id.info).text = s.error ?: "${x.quality} · ${size(x.bytes)}"
        findViewById<Button>(R.id.speed).text = speedName(s.speed)
        seek.max = maxOf(1, s.duration)
        findViewById<TextView>(R.id.total).text = clock(s.duration)
        if (!dragging) { seek.progress = s.position; findViewById<TextView>(R.id.now).text = clock(s.position) }
    }

    override fun onStart() { super.onStart(); main.post(tick) }
    override fun onStop() { main.removeCallbacks(tick); super.onStop() }
    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putLong("id", id) }
}

private val SPEEDS = floatArrayOf(1f, 1.25f, 1.5f, 2f, 0.75f)
fun nextSpeed(s: Float) = SPEEDS[(SPEEDS.indexOfFirst { it == s } + 1) % SPEEDS.size]
fun speedName(s: Float) = (if (s % 1f == 0f) "${s.toInt()}" else "$s") + "×"

fun clock(ms: Int): String {
    val s = maxOf(0, ms) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
