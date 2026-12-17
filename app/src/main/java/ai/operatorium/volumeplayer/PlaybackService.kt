package ai.operatorium.volumeplayer

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import android.os.Bundle
import android.os.PowerManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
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

    private val wakeLock: PowerManager.WakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${packageName}:resume")
            .apply { setReferenceCounted(false) }
    }

    private var pausedByZero = false
    private var savedPositionMs = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        pausedByZero = PlaylistStore.pausedByZero(this)
        savedPositionMs = PlaylistStore.position(this)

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
            player.setMediaItems(storedPaths.map(::mediaItemFromFile), 0, savedPositionMs)
        }

        player.addListener(object : Player.Listener {
            override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
                if (volume <= 0 || muted) {
                    if (player.isPlaying) pauseForZero()
                } else if (pausedByZero) {
                    resumeFromZero()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) return
                when {
                    pausedByZero && isSilent() -> {
                        // An explicit play while still silent must not advance the saved position.
                        player.pause()
                    }

                    pausedByZero -> {
                        clearPausedByZero()
                        player.seekTo(savedPositionMs)
                    }

                    isSilent() && player.mediaItemCount > 0 -> pauseForZero()
                    else -> triggerNotificationUpdate()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    releaseWakeLock()
                    triggerNotificationUpdate()
                } else if (!pausedByZero && ::player.isInitialized) {
                    savedPositionMs = player.currentPosition.coerceAtLeast(0L)
                    persistState()
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                PlaylistStore.savePaths(this@PlaybackService, pathsOf(player))
            }
        })

        session = MediaSession.Builder(this, player).build()
        addSession(session)

        publishState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> {
                if (player.isPlaying) {
                    player.pause()
                } else {
                    if (player.mediaItemCount == 0) {
                        val paths = PlaylistStore.paths(this)
                        if (paths.isNotEmpty()) {
                            player.setMediaItems(paths.map(::mediaItemFromFile), 0, savedPositionMs)
                        }
                    }
                    player.play()
                }
                triggerNotificationUpdate()
            }

            ACTION_STOP -> stopPlaybackAndSelf()

            ACTION_RESET -> {
                savedPositionMs = 0L
                pausedByZero = false
                persistState()
                publishState()
                triggerNotificationUpdate()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onUpdateNotification(
        mediaSession: MediaSession,
        startInForegroundRequired: Boolean,
    ) {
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
        releaseWakeLock()
        if (::session.isInitialized) session.release()
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

    private fun isSilent(): Boolean =
        player.deviceVolume <= 0 || player.isDeviceMuted

    private fun pauseForZero() {
        if (pausedByZero) return
        savedPositionMs = player.currentPosition.coerceAtLeast(0L)
        pausedByZero = true
        persistState()
        player.pause()
        publishState()
        triggerNotificationUpdate()
    }

    private fun resumeFromZero() {
        if (!pausedByZero) return
        pausedByZero = false
        persistState()
        publishState()
        acquireWakeLock()
        player.seekTo(savedPositionMs)
        player.play()
        triggerNotificationUpdate()
    }

    private fun clearPausedByZero() {
        if (!pausedByZero) return
        pausedByZero = false
        persistState()
        publishState()
        triggerNotificationUpdate()
    }

    private fun persistState() {
        PlaylistStore.savePosition(this, savedPositionMs)
        PlaylistStore.savePausedByZero(this, pausedByZero)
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

    private fun stopPlaybackAndSelf() {
        savedPositionMs = if (::player.isInitialized) player.currentPosition.coerceAtLeast(0L) else 0L
        pausedByZero = false
        persistState()
        releaseWakeLock()
        if (::player.isInitialized) player.pause()
        if (::session.isInitialized) publishState()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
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
