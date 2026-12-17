package ai.operatorium.volumeplayer

internal const val RESUME_WINDOW_MS = 10 * 60 * 1_000L

/** Monotonic deadline, valid only during the boot in which the pause happened. */
internal data class ResumeDeadline(val elapsedRealtimeMs: Long, val bootCount: Int) {
    fun remainingMs(nowElapsedMs: Long, currentBootCount: Int): Long =
        if (bootCount != currentBootCount) 0L
        else (elapsedRealtimeMs - nowElapsedMs).coerceIn(0L, RESUME_WINDOW_MS)

    companion object {
        fun start(nowElapsedMs: Long, bootCount: Int) =
            ResumeDeadline(nowElapsedMs + RESUME_WINDOW_MS, bootCount)
    }
}
