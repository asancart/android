package io.github.asancart.android.core.time

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceTimeTest {
    private val wall = Instant.parse("2026-12-15T08:00:00Z")
    private val start = Moment(wall, elapsedMs = 500_000, boot = 7)
    private val wait = Wait(start, Duration.ofSeconds(100))

    private fun later(sec: Long, wallShift: Duration = Duration.ZERO) = Moment(wall.plusSeconds(sec).plus(wallShift), 500_000 + sec * 1000, 7)

    /** [sec] after [start] by the wall clock, the phone restarted 5 s before. */
    private fun rebooted(sec: Long, wallShift: Duration = Duration.ZERO) = Moment(wall.plusSeconds(sec).plus(wallShift), 5_000, 8)

    @Test
    fun `a wait ends after its length whatever the wall clock does`() {
        for (shift in listOf(Duration.ZERO, Duration.ofDays(-400), Duration.ofDays(400))) {
            assertEquals(Duration.ofSeconds(60), wait.remaining(later(40, shift)), "shift $shift")
            assertTrue(wait.over(later(100, shift)), "shift $shift")
        }
    }

    @Test
    fun `it goes on across a restart, by the wall clock`() {
        assertEquals(Duration.ofSeconds(60), wait.remaining(rebooted(40)))
        assertTrue(wait.over(rebooted(100)))
        assertTrue(wait.over(rebooted(40, Duration.ofDays(1))))
    }

    @Test
    fun `the clock set back during a restart makes it wait once more at most, not until the old time`() {
        val boot = rebooted(40, Duration.ofDays(-30))
        assertEquals(Duration.ofSeconds(100), wait.remaining(boot))
        val moved = wait.inBootOf(boot)
        // From here the wall clock doesn't count any more.
        val after = Moment(boot.wall.minus(Duration.ofDays(3)), boot.elapsedMs + 70_000, boot.boot)
        assertEquals(Duration.ofSeconds(30), moved.remaining(after))
    }

    @Test
    fun `moving into this boot keeps what has passed`() {
        val boot = rebooted(40)
        assertEquals(Duration.ofSeconds(60), wait.inBootOf(boot).remaining(boot))
        assertEquals(wait, wait.inBootOf(later(40)))
        // A phone without a boot count: less time since boot than before tells the restart.
        assertEquals(Duration.ofSeconds(40), start.passed(Moment(wall.plusSeconds(40), 5_000, 7)))
    }
}
