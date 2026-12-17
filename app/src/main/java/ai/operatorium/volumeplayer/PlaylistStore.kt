package ai.operatorium.volumeplayer

import android.content.Context
import androidx.core.content.edit

private const val PREFS_NAME = "volume_player"
private const val KEY_PATHS = "paths"
private const val KEY_POSITION = "position"
private const val KEY_PAUSED = "paused_by_zero"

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

    fun savePosition(context: Context, positionMs: Long) {
        prefs(context).edit { putLong(KEY_POSITION, positionMs.coerceAtLeast(0L)) }
    }

    fun pausedByZero(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSED, false)

    fun savePausedByZero(context: Context, value: Boolean) {
        prefs(context).edit { putBoolean(KEY_PAUSED, value) }
    }
}
