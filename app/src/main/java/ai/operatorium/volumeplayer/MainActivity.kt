package ai.operatorium.volumeplayer

import android.Manifest
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch

@UnstableApi
class MainActivity : ComponentActivity() {

    private val controllerState = mutableStateOf<MediaController?>(null)
    private val notificationsGranted = mutableStateOf(true)
    private val sessionExtras = mutableStateOf(Bundle.EMPTY)
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var pendingItems: List<MediaItem>? = null
    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isTaskRoot) finishAndRemoveTask() else finish()
        }
    }

    private val openAudioLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            importUris(uris)
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            notificationsGranted.value = granted
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(
            this,
            closeReceiver,
            IntentFilter(ACTION_CLOSE_PLAYER),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        notificationsGranted.value = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!notificationsGranted.value) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token)
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                    sessionExtras.value = extras
                }

                override fun onDisconnected(controller: MediaController) {
                    controllerState.value = null
                }
            })
            .buildAsync()
        controllerFuture = future
        future.addListener({
            controllerState.value = try {
                future.get()
            } catch (e: Exception) {
                null
            }
            sessionExtras.value = controllerState.value?.sessionExtras ?: Bundle.EMPTY
            pendingItems?.let { items ->
                applyItems(controllerState.value, items)
                pendingItems = null
            }
        }, ContextCompat.getMainExecutor(this))

        handleIncomingIntent(intent)

        setContent {
            VolumePlayerTheme {
                PlayerScreen(
                    controller = controllerState.value,
                    onOpenAudio = { openAudioLauncher.launch(arrayOf("audio/*")) },
                    onNotificationSettings = ::openNotificationSettings,
                    notificationsGranted = notificationsGranted.value,
                    pausedByZero = sessionExtras.value.getBoolean(KEY_PAUSED_BY_ZERO, false),
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Reconcile the monotonic deadline before a returning UI can resume expired playback.
        if (PlaylistStore.pausedByZero(this)) {
            startService(Intent(this, PlaybackService::class.java).setAction(ACTION_CHECK_TIMEOUT))
        }
    }

    override fun onDestroy() {
        unregisterReceiver(closeReceiver)
        controllerState.value = null
        controllerFuture?.let(MediaController::releaseFuture)
        super.onDestroy()
    }

    private fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val items = AudioLibrary.import(this@MainActivity, uris)
            if (items.isEmpty()) return@launch
            PlaylistStore.savePaths(this@MainActivity, AudioLibrary.paths(items))
            startService(Intent(this@MainActivity, PlaybackService::class.java).setAction(ACTION_RESET))
            applyItems(controllerState.value, items)
        }
    }

    private fun applyItems(controller: MediaController?, items: List<MediaItem>) {
        if (controller == null) {
            pendingItems = items
            return
        }
        controller.setMediaItems(items, 0, 0L)
        controller.prepare()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uris = mutableListOf<Uri>()
        intent?.data?.let(uris::add)
        intent?.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index)?.uri?.let(uris::add)
            }
        }
        if (uris.isNotEmpty()) importUris(uris)
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        startActivity(intent)
    }
}
