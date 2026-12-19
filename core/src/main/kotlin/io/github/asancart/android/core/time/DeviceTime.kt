package io.github.asancart.android.core.time

import java.time.Duration
import java.time.Instant

/**
 * A moment on the phone, for measuring how long ago it was. The wall clock ([wall]) can jump either
 * way (the user or the network sets it), so time passed is measured with the time since boot
 * ([elapsedMs], which counts sleep too) while the phone hasn't restarted ([boot], the boot count).
 */
data class Moment(val wall: Instant, val elapsedMs: Long, val boot: Int) {
    private fun sameBoot(now: Moment) = boot == now.boot && now.elapsedMs >= elapsedMs

    /**
     * Time from this moment to [now], never negative. Across a restart only the wall clock is left; if
     * that says [now] is earlier, the clock was set back and nothing has passed: what waits from here
     * waits once in full, not until the clock gets there again.
     */
    fun passed(now: Moment): Duration =
        if (sameBoot(now)) Duration.ofMillis(now.elapsedMs - elapsedMs) else Duration.between(wall, now.wall).coerceAtLeast(Duration.ZERO)

    /** This moment in [now]'s boot, so later wall clock changes don't count any more. */
    fun inBootOf(now: Moment): Moment {
        if (sameBoot(now)) return this
        val ago = passed(now)
        return Moment(now.wall.minus(ago), now.elapsedMs - ago.toMillis(), now.boot)
    }
}

/** The phone's clock as a [Moment]. */
fun interface DeviceClock {
    fun now(): Moment
}

/** A wait of [length] that began at [from]. It ends after that much time, whatever the wall clock does. */
data class Wait(val from: Moment, val length: Duration) {
    /** What is left at [now]: zero when it is over, never more than [length]. */
    fun remaining(now: Moment): Duration = length.minus(from.passed(now)).coerceAtLeast(Duration.ZERO)

    fun over(now: Moment): Boolean = remaining(now).isZero

    fun inBootOf(now: Moment): Wait = copy(from = from.inBootOf(now))
}
