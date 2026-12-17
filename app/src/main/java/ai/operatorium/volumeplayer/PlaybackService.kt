package ai.operatorium.volumeplayer

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import androidx.core.app.NotificationCompat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

@UnstableApi
class PlaybackService : MediaSessionService() {

    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private val silentMediaOutput = SilentMediaOutput()
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable { expireResumeWindow() }
    private val timeoutAlarm = AlarmManager.OnAlarmListener { expireResumeWindow() }
    private var resumeDeadline: ResumeDeadline? = null
    private var shuttingDown = false
    private var resourcesReleased = false
    private var notificationDismissed = false

    private val bootCount: Int
        get() = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)

    private val wakeLock: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${packageName}:resume")
            .apply { setReferenceCounted(false) }
    }

    private var pausedByZero = false
    private var savedPositionMs = 0L
    private var savedMediaIndex = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        pausedByZero = PlaylistStore.pausedByZero(this)
        savedPositionMs = PlaylistStore.position(this)
        savedMediaIndex = PlaylistStore.mediaIndex(this)
        resumeDeadline = PlaylistStore.resumeDeadline(this)

        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // Media3 only observes system volume and emits callbacks when this is enabled.
            .setDeviceVolumeControlEnabled(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        val storedPaths = PlaylistStore.paths(this)
        if (storedPaths.isNotEmpty()) {
            savedMediaIndex = savedMediaIndex.coerceIn(storedPaths.indices)
            player.setMediaItems(storedPaths.map(::mediaItemFromFile), savedMediaIndex, savedPositionMs)
            player.prepare()
        }

        player.addListener(object : Player.Listener {
            override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
                if (shuttingDown || expireResumeWindow()) return
                // Read the current stream state; Media3's asynchronous cache may lag behind it.
                if (isSilent()) {
                    if (player.playWhenReady) pauseForZero()
                } else if (pausedByZero) {
                    resumeFromZero()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (shuttingDown || expireResumeWindow() || !playWhenReady) return
                notificationDismissed = false
                when {
                    pausedByZero && isSilent() -> {
                        // An explicit play while still silent must not advance the saved position.
                        player.pause()
                    }

                    pausedByZero -> {
                        clearPausedByZero()
                        player.seekTo(savedMediaIndex, savedPositionMs)
                    }

                    isSilent() && player.mediaItemCount > 0 -> pauseForZero()
                    else -> triggerNotificationUpdate()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (shuttingDown) return
                if (isPlaying && player.isPlaying && !pausedByZero) {
                    silentMediaOutput.stop()
                    releaseWakeLock()
                    triggerNotificationUpdate()
                } else if (!pausedByZero && ::player.isInitialized) {
                    savedPositionMs = player.currentPosition.coerceAtLeast(0L)
                    savedMediaIndex = player.currentMediaItemIndex.coerceAtLeast(0)
                    persistState()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!shuttingDown) {
                    clearPausedByZero()
                    player.pause()
                    releaseWakeLock()
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (shuttingDown) return
                PlaylistStore.savePaths(this@PlaybackService, pathsOf(player))
            }
        })

        // Explicit controller pauses cancel waiting even if the raw player is already paused.
        val sessionPlayer = object : ForwardingPlayer(player) {
            override fun play() {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                super.play()
            }

            override fun pause() {
                clearPausedByZero()
                super.pause()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (!playWhenReady) clearPausedByZero()
                super.setPlayWhenReady(playWhenReady)
            }

            override fun stop() {
                clearPausedByZero()
                super.stop()
            }
        }
        session = MediaSession.Builder(this, sessionPlayer).build()
        addSession(session)

        publishState()
        if (pausedByZero && !expireResumeWindow()) {
            if (player.mediaItemCount == 0 || !silentMediaOutput.start()) {
                stopPlaybackAndSelf(closeTask = true)
            } else {
                scheduleResumeTimeout()
                triggerNotificationUpdate()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (shuttingDown || expireResumeWindow()) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_TOGGLE -> {
                if (player.isPlaying) {
                    clearPausedByZero()
                    player.pause()
                } else {
                    if (player.mediaItemCount == 0) {
                        val paths = PlaylistStore.paths(this)
                        if (paths.isNotEmpty()) {
                            savedMediaIndex = savedMediaIndex.coerceIn(paths.indices)
                            player.setMediaItems(paths.map(::mediaItemFromFile), savedMediaIndex, savedPositionMs)
                        }
                    }
                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                    player.play()
                }
                triggerNotificationUpdate()
            }

            ACTION_STOP -> stopPlaybackAndSelf()

            ACTION_RESET -> {
                cancelResumeTimeout()
                silentMediaOutput.stop()
                resumeDeadline = null
                savedPositionMs = 0L
                savedMediaIndex = 0
                pausedByZero = false
                persistState()
                publishState()
                triggerNotificationUpdate()
            }

            ACTION_CHECK_TIMEOUT -> return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (shuttingDown || expireResumeWindow()) null else session

    override fun onUpdateNotification(
        mediaSession: MediaSession,
        startInForegroundRequired: Boolean,
    ) {
        if (shuttingDown || notificationDismissed) return
        val keepInForeground =
            startInForegroundRequired || pausedByZero || player.isPlaying || player.playWhenReady
        if (keepInForeground) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(mediaSession),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopPlaybackAndSelf()
    }

    override fun onDestroy() {
        shuttingDown = true
        releasePlaybackResources()
        super.onDestroy()
    }

    private fun releasePlaybackResources() {
        if (resourcesReleased) return
        resourcesReleased = true
        cancelResumeTimeout()
        silentMediaOutput.stop()
        releaseWakeLock()
        if (::session.isInitialized) {
            removeSession(session)
            session.release()
        }
        if (::player.isInitialized) player.release()
    }

    private fun isSilent(): Boolean =
        getSystemService(AudioManager::class.java).let { audioManager ->
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0 ||
                audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        }

    private fun pauseForZero() {
        if (shuttingDown || pausedByZero) return
        savedPositionMs = player.currentPosition.coerceAtLeast(0L)
        savedMediaIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        pausedByZero = true
        resumeDeadline = ResumeDeadline.start(SystemClock.elapsedRealtime(), bootCount)
        persistState()
        // Start before pausing the content so the music output remains continuously active.
        if (!silentMediaOutput.start()) {
            stopPlaybackAndSelf(closeTask = true)
            return
        }
        player.pause()
        publishState()
        scheduleResumeTimeout()
        triggerNotificationUpdate()
    }

    private fun resumeFromZero() {
        if (shuttingDown || !pausedByZero || expireResumeWindow()) return
        cancelResumeTimeout()
        resumeDeadline = null
        pausedByZero = false
        persistState()
        publishState()
        acquireWakeLock()
        player.seekTo(savedMediaIndex, savedPositionMs)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
        silentMediaOutput.stop()
        triggerNotificationUpdate()
    }

    private fun clearPausedByZero() {
        if (shuttingDown) return
        cancelResumeTimeout()
        silentMediaOutput.stop()
        resumeDeadline = null
        if (!pausedByZero) return
        pausedByZero = false
        persistState()
        publishState()
        triggerNotificationUpdate()
    }

    private fun persistState() {
        PlaylistStore.savePlaybackState(this, savedPositionMs, savedMediaIndex, resumeDeadline)
    }

    private fun expireResumeWindow(): Boolean {
        if (shuttingDown) return true
        if (!pausedByZero) return false
        val remaining = resumeDeadline?.remainingMs(SystemClock.elapsedRealtime(), bootCount) ?: 0L
        if (remaining > 0) return false
        stopPlaybackAndSelf(closeTask = true)
        return true
    }

    private fun scheduleResumeTimeout() {
        cancelResumeTimeout()
        val deadline = resumeDeadline ?: return
        if (expireResumeWindow()) return
        val remaining = deadline.remainingMs(SystemClock.elapsedRealtime(), bootCount)
        timeoutHandler.postDelayed(timeoutRunnable, remaining)
        // Listener-based exact alarms need no exact-alarm permission and include time asleep.
        // The foreground service owns the listener for the entire waiting window.
        try {
            getSystemService(AlarmManager::class.java).setExact(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                deadline.elapsedRealtimeMs,
                "volume-resume-timeout",
                timeoutAlarm,
                timeoutHandler,
            )
        } catch (e: SecurityException) {
            Log.w("PlaybackService", "Exact timeout unavailable; using the playback timer", e)
        }
    }

    private fun cancelResumeTimeout() {
        timeoutHandler.removeCallbacks(timeoutRunnable)
        getSystemService(AlarmManager::class.java).cancel(timeoutAlarm)
    }

    private fun publishState() {
        val extras = Bundle().apply {
            putBoolean(KEY_PAUSED_BY_ZERO, pausedByZero)
            putLong(KEY_SAVED_POSITION, savedPositionMs)
        }
        session.setSessionExtras(extras)
    }

    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) wakeLock.acquire(10_000L)
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    private fun stopPlaybackAndSelf(closeTask: Boolean = false) {
        if (shuttingDown) return
        shuttingDown = closeTask
        notificationDismissed = true
        if (!pausedByZero && ::player.isInitialized) {
            savedPositionMs = player.currentPosition.coerceAtLeast(0L)
            savedMediaIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        }
        pausedByZero = false
        resumeDeadline = null
        cancelResumeTimeout()
        silentMediaOutput.stop()
        releaseWakeLock()
        persistState()
        if (::player.isInitialized) player.pause()
        if (::session.isInitialized) publishState()
        // A visible, bound UI can still play again after Stop. A timeout also disconnects it.
        if (closeTask) releasePlaybackResources()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        if (closeTask) {
            sendBroadcast(Intent(ACTION_CLOSE_PLAYER).setPackage(packageName))
            getSystemService(ActivityManager::class.java).appTasks.forEach { task ->
                if (task.taskInfo?.baseActivity?.packageName == packageName) task.finishAndRemoveTask()
            }
        }
        stopSelf()
    }

    private fun buildNotification(mediaSession: MediaSession): Notification {
        val title = player.currentMediaItem?.mediaMetadata?.title?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_name)
        val text = when {
            pausedByZero -> getString(R.string.notification_waiting)
            player.isPlaying -> getString(R.string.notification_playing)
            else -> getString(R.string.notification_paused)
        }

        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleIntent = servicePendingIntent(ACTION_TOGGLE, 1)
        val stopIntent = servicePendingIntent(ACTION_STOP, 2)
        val actionIcon = if (player.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val actionLabel = if (player.isPlaying) getString(R.string.pause) else getString(R.string.play)

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setDeleteIntent(stopIntent)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(actionIcon, actionLabel, toggleIntent)
            .addAction(android.R.drawable.ic_delete, getString(R.string.stop), stopIntent)
            .setStyle(
                androidx.media3.session.MediaStyleNotificationHelper.MediaStyle(mediaSession)
                    .setShowActionsInCompactView(0, 1)
            )
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun pathsOf(player: Player): List<String> =
        (0 until player.mediaItemCount).mapNotNull { index ->
            player.getMediaItemAt(index).localConfiguration?.uri?.path
        }

    private fun mediaItemFromFile(path: String): MediaItem =
        AudioLibrary.mediaItemFromFile(java.io.File(path))

    private fun createNotificationChannel() {
        val channel = NotificationChannelCompat.Builder(
            NOTIFICATION_CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_LOW,
        )
            .setName(getString(R.string.channel_name))
            .setDescription(getString(R.string.channel_description))
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }
}
