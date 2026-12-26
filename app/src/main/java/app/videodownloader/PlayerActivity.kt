package app.videodownloader

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Video player on Android's built-in decoder. Tap: controls. Double-tap left or right: skip
 * 10 seconds. Swipe sideways: seek. Swipe up or down: volume (right half), brightness (left half).
 */
class PlayerActivity : Activity() {
    private enum class Swipe { NONE, SEEK, VOLUME, BRIGHTNESS }

    private lateinit var video: VideoView
    private lateinit var controls: View
    private lateinit var seek: SeekBar
    private lateinit var hint: TextView
    private lateinit var audio: AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var media: MediaPlayer? = null
    private var position = 0
    private var playing = true
    private var dragging = false
    private var speed = 1f

    private var swipe = Swipe.NONE
    private var startValue = 0f
    private var target = 0

    private val tick = object : Runnable { override fun run() { refresh(); main.postDelayed(this, 500) } }
    private val hide = Runnable { if (video.isPlaying && !dragging) controls.visibility = View.GONE }
    private val hideHint = Runnable { hint.visibility = View.GONE }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.player)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC
        video = findViewById(R.id.video)
        controls = findViewById(R.id.controls)
        seek = findViewById(R.id.seek)
        hint = findViewById(R.id.hint)
        findViewById<TextView>(R.id.title).text = intent.getStringExtra("title")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = findViewById<View>(R.id.root)
        @Suppress("DEPRECATION")
        root.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN
        val gestures = GestureDetector(this, Gestures(root))
        val touch = View.OnTouchListener { _, e ->
            gestures.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (swipe == Swipe.SEEK && e.actionMasked == MotionEvent.ACTION_UP) video.seekTo(target)
                swipe = Swipe.NONE
            }
            true
        }
        root.setOnTouchListener(touch)
        controls.setOnTouchListener(touch)

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.open).setOnClickListener {
            try { startActivity(Intent.createChooser(Open.outside(this, intent.data!!, true), "Open with")) }
            catch (e: Exception) { Toast.makeText(this, "No other player found", Toast.LENGTH_SHORT).show() }
        }
        findViewById<View>(R.id.rew).setOnClickListener { jump(-10_000) }
        findViewById<View>(R.id.fwd).setOnClickListener { jump(10_000) }
        findViewById<View>(R.id.play).setOnClickListener {
            playing = !video.isPlaying
            if (playing) play() else video.pause()
            refresh(); reveal()
        }
        findViewById<Button>(R.id.speed).setOnClickListener {
            speed = nextSpeed(speed)
            (it as Button).text = speedName(speed)
            applySpeed(); reveal()
        }
        findViewById<View>(R.id.rotate).setOnClickListener {
            val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (wide) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            reveal()
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) findViewById<TextView>(R.id.now).text = clock(p) }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; video.seekTo(s.progress); reveal() }
        })
        video.setOnPreparedListener {
            media = it
            seek.max = video.duration
            findViewById<TextView>(R.id.total).text = clock(video.duration)
            if (playing) applySpeed()
            reveal()
        }
        video.setOnCompletionListener { playing = false; refresh(); controls.visibility = View.VISIBLE }
        video.setOnErrorListener { _, _, _ ->
            media = null
            Toast.makeText(this, "This phone cannot play this file here. Try another player or a lower quality.", Toast.LENGTH_LONG).show()
            controls.visibility = View.VISIBLE
            true
        }
        AudioService.live?.pause()
        position = b?.getInt("pos") ?: 0
        video.setVideoURI(intent.data)
        val p = getSharedPreferences("choice", MODE_PRIVATE)
        if (!p.getBoolean("gestures_shown", false)) {
            p.edit().putBoolean("gestures_shown", true).apply()
            say("Swipe up or down\nLeft side: brightness · Right side: volume\n\nSwipe sideways: seek\nDouble-tap: skip 10 seconds", 6000)
        }
    }

    private inner class Gestures(private val area: View) : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (controls.visibility == View.VISIBLE && video.isPlaying) controls.visibility = View.GONE else reveal()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val forward = e.x > area.width / 2
            jump(if (forward) 10_000 else -10_000)
            say(if (forward) "+10 seconds" else "−10 seconds", 700)
            return true
        }

        override fun onScroll(a: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
            if (a == null || a.y < area.height * 0.06f) return false // leave the edge for the notification shade
            val x = e.x - a.x
            val up = (a.y - e.y) / (area.height * 0.6f)
            if (swipe == Swipe.NONE) {
                swipe = if (abs(dx) > abs(dy)) Swipe.SEEK else if (a.x > area.width / 2) Swipe.VOLUME else Swipe.BRIGHTNESS
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                startValue = when (swipe) {
                    Swipe.VOLUME -> audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max.toFloat()
                    Swipe.BRIGHTNESS -> window.attributes.screenBrightness.takeIf { it >= 0 }
                        ?: (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f).coerceIn(0f, 1f)
                    else -> video.currentPosition.toFloat()
                }
            }
            when (swipe) {
                Swipe.SEEK -> if (video.duration > 0) { // a full-width swipe moves 90 seconds, or the whole of a shorter video
                    target = (startValue + x / area.width * minOf(90_000, video.duration)).toInt().coerceIn(0, video.duration)
                    say("${clock(target)} / ${clock(video.duration)}")
                }
                Swipe.VOLUME -> {
                    val v = (startValue + up).coerceIn(0f, 1f)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).roundToInt(), 0)
                    say("Volume ${(v * 100).roundToInt()}%")
                }
                Swipe.BRIGHTNESS -> {
                    val v = (startValue + up).coerceIn(0.01f, 1f)
                    window.attributes = window.attributes.apply { screenBrightness = v }
                    say("Brightness ${(v * 100).roundToInt()}%")
                }
                Swipe.NONE -> {}
            }
            return true
        }
    }

    private fun say(text: String, ms: Long = 900) {
        hint.text = text
        hint.visibility = View.VISIBLE
        main.removeCallbacks(hideHint)
        main.postDelayed(hideHint, ms)
    }

    private fun play() { video.start(); applySpeed() }

    /** Setting a speed starts playback, so this is only used while playing. */
    private fun applySpeed() { if (playing) try { media?.let { it.playbackParams = it.playbackParams.setSpeed(speed) } } catch (_: Exception) {} }

    private fun reveal() {
        controls.visibility = View.VISIBLE
        main.removeCallbacks(hide)
        main.postDelayed(hide, 3500)
    }

    private fun jump(ms: Int) {
        video.seekTo((video.currentPosition + ms).coerceIn(0, maxOf(0, video.duration)))
        if (controls.visibility == View.VISIBLE) reveal()
    }

    private fun refresh() {
        findViewById<ImageButton>(R.id.play).setImageResource(if (video.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        if (!dragging && video.duration > 0) {
            seek.progress = video.currentPosition
            findViewById<TextView>(R.id.now).text = clock(video.currentPosition)
        }
    }

    override fun onResume() {
        super.onResume()
        if (position > 0) video.seekTo(position)
        if (playing) video.start()
        main.post(tick)
    }

    override fun onPause() {
        main.removeCallbacksAndMessages(null)
        hint.visibility = View.GONE
        position = video.currentPosition
        playing = video.isPlaying
        video.pause()
        media = null // released with the picture; a new one arrives when playback is prepared again
        controls.visibility = View.VISIBLE
        super.onPause()
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putInt("pos", position) }
}
