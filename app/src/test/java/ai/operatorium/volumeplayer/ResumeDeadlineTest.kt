package ai.operatorium.volumeplayer

import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeDeadlineTest {
    @Test
    fun `new pause gets ten minutes from the pause time`() {
        val deadline = ResumeDeadline.start(nowElapsedMs = 123_000L, bootCount = 7)
        assertEquals(600_000L, deadline.remainingMs(123_000L, 7))
        assertEquals(1L, deadline.remainingMs(722_999L, 7))
        assertEquals(0L, deadline.remainingMs(723_000L, 7))
    }

    @Test
    fun `elapsed sleep time counts towards expiry`() {
        val deadline = ResumeDeadline.start(nowElapsedMs = 50_000L, bootCount = 7)
        assertEquals(0L, deadline.remainingMs(50_000L + 20 * 60_000L, 7))
    }

    @Test
    fun `restoring persisted deadline keeps only the original remaining time`() {
        val original = ResumeDeadline.start(nowElapsedMs = 50_000L, bootCount = 7)
        val restored = ResumeDeadline(original.elapsedRealtimeMs, original.bootCount)
        assertEquals(120_000L, restored.remainingMs(530_000L, 7))
        assertEquals(0L, restored.remainingMs(650_000L, 7))
    }

    @Test
    fun `old boot cannot rearm a waiting player after reboot`() {
        val deadline = ResumeDeadline.start(nowElapsedMs = 9_000_000L, bootCount = 7)
        assertEquals(0L, deadline.remainingMs(nowElapsedMs = 1_000L, currentBootCount = 8))
    }

    @Test
    fun `a later pause gets its own full window`() {
        val firstPause = ResumeDeadline.start(nowElapsedMs = 50_000L, bootCount = 7)
        val secondPause = ResumeDeadline.start(nowElapsedMs = 800_000L, bootCount = 7)
        assertEquals(0L, firstPause.remainingMs(800_000L, 7))
        assertEquals(600_000L, secondPause.remainingMs(800_000L, 7))
    }
}
