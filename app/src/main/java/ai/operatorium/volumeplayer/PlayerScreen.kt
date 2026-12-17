package ai.operatorium.volumeplayer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

private val Background = Color(0xFF101010)
private val Accent = Color(0xFF8AB4F8)
private val Muted = Color(0xFF9AA0A6)

@Composable
fun VolumePlayerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Background,
            surface = Background,
            primary = Accent,
            onPrimary = Background,
        ),
        content = content,
    )
}

private data class PlayerUiState(
    val title: String = "",
    val hasTrack: Boolean = false,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

@Composable
private fun rememberPlayerState(controller: MediaController?): PlayerUiState {
    var state by remember { mutableStateOf(PlayerUiState()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    DisposableEffect(controller) {
        if (controller == null) return@DisposableEffect onDispose {}
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                state = stateFrom(controller)
            }
        }
        controller.addListener(listener)
        state = stateFrom(controller)
        onDispose { controller.removeListener(listener) }
    }

    LaunchedEffect(controller, lifecycle, state.isPlaying) {
        if (controller != null && state.isPlaying) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    state = state.copy(positionMs = controller.currentPosition)
                    delay(500L)
                }
            }
        }
    }

    return state
}

private fun stateFrom(controller: MediaController): PlayerUiState =
    PlayerUiState(
        title = controller.currentMediaItem?.mediaMetadata?.title?.toString().orEmpty(),
        hasTrack = controller.mediaItemCount > 0,
        isPlaying = controller.isPlaying,
        positionMs = controller.currentPosition,
        durationMs = controller.duration.takeIf { it > 0 } ?: 0L,
    )

@Composable
fun PlayerScreen(
    controller: MediaController?,
    onOpenAudio: () -> Unit,
    onNotificationSettings: () -> Unit,
    notificationsGranted: Boolean,
    pausedByZero: Boolean,
) {
    val state = rememberPlayerState(controller)

    Surface(modifier = Modifier.fillMaxSize(), color = Background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = state.title.ifBlank { stringResource(R.string.no_track) },
                style = MaterialTheme.typography.titleLarge,
                color = Color.White,
                textAlign = TextAlign.Center,
            )

            val subtitle = when {
                pausedByZero -> stringResource(R.string.waiting_for_volume)
                state.isPlaying -> stringResource(R.string.playing)
                state.hasTrack -> stringResource(R.string.paused)
                else -> ""
            }
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(text = subtitle, style = MaterialTheme.typography.bodyMedium, color = Muted)
            }

            Spacer(Modifier.height(32.dp))

            if (state.durationMs > 0) {
                LinearProgressIndicator(
                    progress = {
                        (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp),
                    color = Accent,
                    trackColor = Muted.copy(alpha = 0.25f),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "${formatTime(state.positionMs)} / ${formatTime(state.durationMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
                Spacer(Modifier.height(24.dp))
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onOpenAudio) {
                    Text(text = stringResource(R.string.open_audio))
                }
                FilledIconButton(
                    onClick = {
                        if (state.isPlaying) controller?.pause() else controller?.play()
                    },
                    modifier = Modifier.size(64.dp),
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = stringResource(
                            if (state.isPlaying) R.string.pause else R.string.play,
                        ),
                        modifier = Modifier.size(32.dp),
                    )
                }
            }

            if (!notificationsGranted) {
                Spacer(Modifier.height(32.dp))
                Text(
                    text = stringResource(R.string.notifications_required),
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = onNotificationSettings) {
                    Text(text = stringResource(R.string.settings))
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val seconds = ms / 1000L
    return "%d:%02d".format(seconds / 60L, seconds % 60L)
}
