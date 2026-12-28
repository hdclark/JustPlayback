package io.github.hdclark.justplayback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class MusicService : Service(), AudioManager.OnAudioFocusChangeListener {

    companion object {
        const val CHANNEL_ID = "playback"
        const val ACTION_PREVIOUS = "io.github.hdclark.justplayback.PREVIOUS"
        const val ACTION_REWIND = "io.github.hdclark.justplayback.REWIND"
        const val ACTION_PLAY_PAUSE = "io.github.hdclark.justplayback.PLAY_PAUSE"
        const val ACTION_FAST_FORWARD = "io.github.hdclark.justplayback.FAST_FORWARD"
        const val ACTION_NEXT = "io.github.hdclark.justplayback.NEXT"
        const val NOTIFICATION_ID = 1
    }

    inner class MusicBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    private val binder = MusicBinder()
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var mediaSession: MediaSession
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var notificationManager: NotificationManager? = null
    private var isPlayerPrepared = false
    private var shouldResumeOnFocusGain = false

    var files: List<MusicFile> = emptyList()
        private set
    private var remaining: MutableList<MusicFile> = mutableListOf()
    var current: MusicFile? = null
        private set
    private val history: MutableList<MusicFile> = mutableListOf()
    private var sessionLabel: String? = null

    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PREVIOUS -> playPrevious()
                ACTION_REWIND -> seekRelative(-10_000)
                ACTION_PLAY_PAUSE -> pauseResume()
                ACTION_FAST_FORWARD -> seekRelative(10_000)
                ACTION_NEXT -> playNext()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)

        createNotificationChannel()

        mediaSession = MediaSession(this, "JustPlayback").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = pauseResume()
                override fun onPause() = pauseResume()
                override fun onSkipToNext() = playNext()
                override fun onSkipToPrevious() = playPrevious()
                override fun onSeekTo(pos: Long) {
                    mediaPlayer?.seekTo(pos.toInt())
                }
                override fun onFastForward() = seekRelative(10_000)
                override fun onRewind() = seekRelative(-10_000)
            })
            isActive = true
        }

        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "JustPlayback::WakeLock"
        ).apply { setReferenceCounted(false) }

        val filter = IntentFilter().apply {
            addAction(ACTION_PREVIOUS)
            addAction(ACTION_REWIND)
            addAction(ACTION_PLAY_PAUSE)
            addAction(ACTION_FAST_FORWARD)
            addAction(ACTION_NEXT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(actionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(actionReceiver, filter)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always call startForeground to satisfy the foreground service 5-second requirement
        // whenever onStartCommand is invoked via startForegroundService().
        val notification = current?.let { file ->
            buildPlaybackNotification(file)
        } ?: Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        startForegroundCompat(notification)
        return START_STICKY
    }

    fun play(file: MusicFile, allFiles: List<MusicFile>, label: String? = null) {
        sessionLabel = label
        files = allFiles
        current = file
        history.clear()
        remaining = allFiles.filter { it.id != file.id }.toMutableList().also { it.shuffle(java.util.Random()) }
        startPlayback(file)
    }

    /** A confirmed trash operation must also remove stale queued/history entries. */
    internal fun removeFromQueue(file: MusicFile) {
        files = files.filterNot { it.sameTrack(file) }
        remaining.removeAll { it.sameTrack(file) }
        history.removeAll { it.sameTrack(file) }
        if (current?.sameTrack(file) == true) stopPlayback()
    }

    fun playNext() {
        if (remaining.isEmpty()) {
            stopPlayback()
            return
        }
        current?.let { history.add(it) }
        val next = remaining.removeAt(0)
        current = next
        startPlayback(next)
    }

    fun playPrevious() {
        if (history.isEmpty()) {
            mediaPlayer?.seekTo(0)
            return
        }
        current?.let { remaining.add(0, it) }
        val prev = history.removeAt(history.lastIndex)
        current = prev
        startPlayback(prev)
    }

    fun seekRelative(ms: Int) {
        mediaPlayer?.let { mp ->
            val duration = mp.duration
            if (duration <= 0) {
                return
            }
            val pos = (mp.currentPosition + ms).coerceIn(0, duration)
            mp.seekTo(pos)
        }
    }

    fun pauseResume() {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            shouldResumeOnFocusGain = false
            mp.pause()
            releaseWakeLockIfHeld()
        } else {
            shouldResumeOnFocusGain = false
            if (isPlayerPrepared && requestAudioFocus()) {
                mp.start()
                acquireWakeLockIfNeeded()
            }
        }
        updateNotification()
        updatePlaybackState()
    }

    fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true

    fun getCurrentPosition(): Int = mediaPlayer?.currentPosition ?: 0

    fun getDuration(): Int = mediaPlayer?.duration ?: 0

    @Suppress("WakelockTimeout")
    private fun startPlayback(file: MusicFile) {
        if (!requestAudioFocus()) return

        mediaPlayer?.reset()
        mediaPlayer?.release()
        isPlayerPrepared = false
        shouldResumeOnFocusGain = false
        mediaPlayer = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            setDataSource(this@MusicService, Uri.parse(file.uri))
            setOnPreparedListener { mp ->
                isPlayerPrepared = true
                mp.start()
                acquireWakeLockIfNeeded()
                updatePlaybackState()
                updateNotification()
            }
            setOnErrorListener { _, _, _ ->
                isPlayerPrepared = false
                releaseWakeLockIfHeld()
                playNext()
                true
            }
            setOnCompletionListener { playNext() }
            prepareAsync()
        }

        updateNotification()
    }

    private fun stopPlayback() {
        if (isPlayerPrepared) {
            try {
                mediaPlayer?.stop()
            } catch (_: IllegalStateException) {
                // The player may still be preparing or transitioning into an error state.
            }
        }
        mediaPlayer?.release()
        mediaPlayer = null
        isPlayerPrepared = false
        shouldResumeOnFocusGain = false
        current = null
        releaseWakeLockIfHeld()
        abandonAudioFocus()
        updatePlaybackState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun getOrCreateAudioFocusRequest(): AudioFocusRequest {
        focusRequest?.let { return it }

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        return AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(this)
            .build()
            .also { focusRequest = it }
    }

    private fun requestAudioFocus(): Boolean {
        val request = getOrCreateAudioFocusRequest()
        val result = audioManager.requestAudioFocus(request)
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                shouldResumeOnFocusGain = false
                mediaPlayer?.pause()
                releaseWakeLockIfHeld()
                updateNotification()
                updatePlaybackState()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                shouldResumeOnFocusGain = mediaPlayer?.isPlaying == true
                mediaPlayer?.pause()
                releaseWakeLockIfHeld()
                updateNotification()
                updatePlaybackState()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                shouldResumeOnFocusGain = mediaPlayer?.isPlaying == true
                mediaPlayer?.setVolume(0.3f, 0.3f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                mediaPlayer?.setVolume(1.0f, 1.0f)
                if (shouldResumeOnFocusGain && isPlayerPrepared && mediaPlayer?.isPlaying != true) {
                    mediaPlayer?.start()
                    acquireWakeLockIfNeeded()
                }
                shouldResumeOnFocusGain = false
                updateNotification()
                updatePlaybackState()
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Playback",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Music playback controls"
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun pendingIntent(action: String): PendingIntent {
        val intent = Intent(action).apply { `package` = packageName }
        return PendingIntent.getBroadcast(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateNotification() {
        val file = current ?: return
        startForegroundCompat(buildPlaybackNotification(file))
    }

    private fun buildPlaybackNotification(file: MusicFile): Notification {
        val isPlaying = mediaPlayer?.isPlaying == true
        val playPauseIcon = if (isPlaying) android.R.drawable.ic_media_pause
                            else android.R.drawable.ic_media_play

        val mainIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(file.name)
            .setContentText(formatNotificationMeta(file))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(mainIntent)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                    "Previous",
                    pendingIntent(ACTION_PREVIOUS)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_rew),
                    "-10s",
                    pendingIntent(ACTION_REWIND)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, playPauseIcon),
                    if (isPlaying) "Pause" else "Play",
                    pendingIntent(ACTION_PLAY_PAUSE)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_ff),
                    "+10s",
                    pendingIntent(ACTION_FAST_FORWARD)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_next),
                    "Next",
                    pendingIntent(ACTION_NEXT)
                ).build()
            )
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(1, 2, 3)
            )
            .build()
    }

    @Suppress("DEPRECATION")
    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updatePlaybackState() {
        val state = if (mediaPlayer?.isPlaying == true)
            PlaybackState.STATE_PLAYING
        else
            PlaybackState.STATE_PAUSED
        val pos = mediaPlayer?.currentPosition?.toLong() ?: 0L
        val playbackState = PlaybackState.Builder()
            .setState(state, pos, 1.0f)
            .setActions(
                PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_FAST_FORWARD or
                PlaybackState.ACTION_REWIND
            )
            .build()
        mediaSession.setPlaybackState(playbackState)
    }

    private fun formatNotificationMeta(file: MusicFile): String {
        val kb = file.size / 1024
        val size = if (kb >= 1024) "%.1f MB".format(kb / 1024.0) else "$kb KB"
        return sessionLabel?.let { "$it • $size" } ?: size
    }

    private fun releaseWakeLockIfHeld() {
        val lock = wakeLock
        if (lock?.isHeld == true) {
            lock.release()
        }
    }

    @Suppress("WakelockTimeout")
    private fun acquireWakeLockIfNeeded() {
        val lock = wakeLock ?: return
        if (!lock.isHeld) {
            // Foreground playback should keep the CPU awake until playback pauses or stops.
            lock.acquire()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(actionReceiver)
        mediaPlayer?.release()
        mediaPlayer = null
        mediaSession.release()
        releaseWakeLockIfHeld()
        abandonAudioFocus()
    }
}
