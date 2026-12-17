package ai.operatorium.volumeplayer

import android.content.Context
import androidx.core.content.edit

private const val PREFS_NAME = "volume_player"
private const val KEY_PATHS = "paths"
private const val KEY_POSITION = "position"
private const val KEY_MEDIA_INDEX = "media_index"
private const val KEY_PAUSED = "paused_by_zero"
private const val KEY_RESUME_DEADLINE = "resume_deadline_elapsed_ms"
private const val KEY_RESUME_BOOT = "resume_boot_count"

object PlaylistStore {

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun paths(context: Context): List<String> =
        prefs(context).getString(KEY_PATHS, "").orEmpty()
            .split('\n')
            .filter { it.isNotBlank() }

    fun savePaths(context: Context, paths: List<String>) {
        prefs(context).edit { putString(KEY_PATHS, paths.joinToString("\n")) }
    }

    fun position(context: Context): Long =
        prefs(context).getLong(KEY_POSITION, 0L)

    fun mediaIndex(context: Context): Int = prefs(context).getInt(KEY_MEDIA_INDEX, 0)

    fun pausedByZero(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSED, false)

    internal fun resumeDeadline(context: Context): ResumeDeadline? {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_PAUSED, false) || !prefs.contains(KEY_RESUME_DEADLINE)) return null
        return ResumeDeadline(
            prefs.getLong(KEY_RESUME_DEADLINE, 0L),
            prefs.getInt(KEY_RESUME_BOOT, -1),
        )
    }

    internal fun savePlaybackState(
        context: Context,
        positionMs: Long,
        mediaIndex: Int,
        deadline: ResumeDeadline?,
    ) {
        prefs(context).edit {
            putLong(KEY_POSITION, positionMs.coerceAtLeast(0L))
            putInt(KEY_MEDIA_INDEX, mediaIndex.coerceAtLeast(0))
            putBoolean(KEY_PAUSED, deadline != null)
            if (deadline != null) {
                putLong(KEY_RESUME_DEADLINE, deadline.elapsedRealtimeMs)
                putInt(KEY_RESUME_BOOT, deadline.bootCount)
            } else {
                remove(KEY_RESUME_DEADLINE)
                remove(KEY_RESUME_BOOT)
            }
        }
    }
}
