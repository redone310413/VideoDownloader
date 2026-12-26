package app.videodownloader

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log

/** Plays audio with the screen off, with controls in the notification, lock screen and headset. */
class AudioService : Service() {
    companion object {
        const val TOGGLE = "toggle"; const val NEXT = "next"; const val PREVIOUS = "previous"; const val STOP = "stop"; const val BACK = "back"
        private const val NOTE = 2
        /** The running player, for the audio screen. Main thread only. */
        var live: AudioService? = null
            private set

        fun play(c: Context, id: Long) {
            val i = Intent(c, AudioService::class.java).putExtra("id", id)
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i)
        }
    }

    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private var player: MediaPlayer? = null
    private var ready = false
    private var resumeAfterCall = false
    private var focus: AudioFocusRequest? = null
    var item: Item? = null; private set
    var speed = 1f; private set
    var error: String? = null; private set
    /** Playing, or about to as soon as the file is ready. */
    var wanted = false; private set

    val duration get() = if (ready) player!!.duration else 0
    val position get() = if (ready) player!!.currentPosition else 0

    /** Without a picture some lock screens leave a gap and push everything aside. */
    private val cover by lazy {
        Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).also { b ->
            val k = Canvas(b)
            k.drawColor(0xFF2A2A2E.toInt())
            getDrawable(R.drawable.ic_audio)!!.run { setBounds(70, 70, 250, 250); draw(k) }
        }
    }

    private val unplugged = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = pause() }
    private val focusChange = AudioManager.OnAudioFocusChangeListener { f -> when (f) {
        AudioManager.AUDIOFOCUS_GAIN -> if (resumeAfterCall) resume()
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { val was = wanted; pause(); resumeAfterCall = was }
        AudioManager.AUDIOFOCUS_LOSS -> pause()
    } }

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        live = this
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        session = MediaSession(this, "VideoDownloader").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resume()
                override fun onPause() = pause()
                override fun onSkipToNext() = skip(1)
                override fun onSkipToPrevious() = skip(-1)
                override fun onSeekTo(pos: Long) = seek(pos.toInt())
                override fun onStop() = stopSelf()
                override fun onCustomAction(action: String, extras: Bundle?) { if (action == BACK) seek(position - 10_000) else if (action == STOP) stopSelf() }
            })
            isActive = true
        }
        registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        when (i?.action) {
            TOGGLE -> toggle()
            NEXT -> skip(1)
            PREVIOUS -> skip(-1)
            BACK -> seek(position - 10_000)
            STOP -> stopSelf()
            else -> {
                val x = Store.list(false, "").firstOrNull { it.id == i?.getLongExtra("id", -1) && it.state == Store.DONE }
                if (x != null) load(x)
            }
        }
        foreground()
        if (item == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun load(x: Item, start: Boolean = true) {
        player?.release()
        ready = false; error = null; item = x; wanted = start
        player = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            setWakeMode(this@AudioService, PowerManager.PARTIAL_WAKE_LOCK)
            setOnPreparedListener { ready = true; if (wanted) resume() else update() }
            setOnCompletionListener { if (!skipTo(1)) { wanted = false; seekTo(0); update() } }
            setOnErrorListener { _, a, b -> Log.w("VideoDownloader", "audio error $a $b"); broken(); true }
            try { setDataSource(this@AudioService, Uri.parse(x.uri)); prepareAsync() } catch (e: Exception) { Log.w("VideoDownloader", "audio", e); broken() }
        }
        update()
    }

    private fun broken() { ready = false; wanted = false; error = "This file cannot be played"; update() }

    /** The other downloads act as a playlist, in the order of the list. */
    private fun skipTo(step: Int): Boolean {
        val all = Store.list(false, "").filter { it.state == Store.DONE }
        val next = all.getOrNull(all.indexOfFirst { it.id == item?.id } + step) ?: return false
        load(next)
        return true
    }

    fun skip(step: Int) { if (step < 0 && position > 4000 || !skipTo(step)) seek(0) }
    fun toggle() = if (wanted) pause() else resume()

    fun resume() {
        val p = player ?: return
        resumeAfterCall = false
        wanted = true
        if (!ready) return
        if (!askFocus()) { wanted = false; update(); return }
        p.playbackParams = p.playbackParams.setSpeed(speed) // also starts playing
        p.start()
        update()
        foreground()
    }

    fun pause() {
        wanted = false; resumeAfterCall = false
        if (ready && player!!.isPlaying) player!!.pause()
        update()
        stopForeground(STOP_FOREGROUND_DETACH) // can now be swiped away
    }

    fun seek(ms: Int) { if (ready) { player!!.seekTo(ms.coerceIn(0, duration)); update() } }

    fun changeSpeed(s: Float) { speed = s; if (ready && player!!.isPlaying) player!!.playbackParams = player!!.playbackParams.setSpeed(s); update() }

    private fun askFocus(): Boolean {
        val r = if (Build.VERSION.SDK_INT >= 26) {
            val f = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setOnAudioFocusChangeListener(focusChange)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).build().also { focus = it }
            audio.requestAudioFocus(f)
        } else @Suppress("DEPRECATION") audio.requestAudioFocus(focusChange, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun update() {
        val x = item ?: return
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, x.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, x.quality).putLong(MediaMetadata.METADATA_KEY_DURATION, duration.toLong())
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover).build())
        session.setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO)
            // One extra button on each side keeps the lock screen row symmetrical.
            .addCustomAction(BACK, "Back 10 seconds", R.drawable.ic_rew).addCustomAction(STOP, "Close", R.drawable.ic_close)
            .setState(if (wanted) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, position.toLong(), speed).build())
        Notes.post(this, NOTE, note())
    }

    private fun foreground() {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(NOTE, note())
    }

    private fun button(icon: Int, text: String, what: String): Notification.Action {
        val i = Intent(this, AudioService::class.java).setAction(what)
        val p = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, 0, i, PendingIntent.FLAG_IMMUTABLE)
            else PendingIntent.getService(this, 0, i, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), text, p).build()
    }

    private fun note(): Notification {
        val x = item
        val b = Notes.quiet(this).setSmallIcon(R.drawable.ic_play).setContentTitle(x?.title ?: "Audio").setContentText(x?.quality).setOngoing(wanted)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setLargeIcon(cover)
            .addAction(button(R.drawable.ic_rew, "Back 10 seconds", BACK))
            .addAction(button(R.drawable.ic_prev, "Previous", PREVIOUS))
            .addAction(if (wanted) button(R.drawable.ic_pause, "Pause", TOGGLE) else button(R.drawable.ic_play, "Play", TOGGLE))
            .addAction(button(R.drawable.ic_next, "Next", NEXT))
            .addAction(button(R.drawable.ic_close, "Close", STOP))
            .setDeleteIntent(PendingIntent.getService(this, 0, Intent(this, AudioService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(1, 2, 3))
        if (x != null) b.setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, AudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE))
        return b.build()
    }

    override fun onDestroy() {
        live = null
        unregisterReceiver(unplugged)
        player?.release()
        session.release()
        if (Build.VERSION.SDK_INT >= 26) focus?.let { audio.abandonAudioFocusRequest(it) } else @Suppress("DEPRECATION") audio.abandonAudioFocus(focusChange)
        stopForeground(STOP_FOREGROUND_REMOVE)
        Notes.cancel(this, NOTE)
    }
}
