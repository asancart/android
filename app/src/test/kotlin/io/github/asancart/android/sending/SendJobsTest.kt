package io.github.asancart.android.sending

import android.app.job.JobInfo
import android.app.job.JobScheduler
import io.github.asancart.android.core.time.DeviceClock
import io.github.asancart.android.core.time.Moment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Duration
import java.time.Instant

/** The wake-up jobs (T4.4): one that runs or may be starting is never replaced, and none is ever missing. */
@RunWith(RobolectricTestRunner::class)
class SendJobsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private var elapsed = 1_000_000L
    private var boot = 1
    private val clock = DeviceClock { Moment(Instant.EPOCH, elapsed, boot) }
    private val a = SendJobs.JOB_IDS[0]
    private val b = SendJobs.JOB_IDS[1]

    /** As in a new process: nothing in memory, the jobs as the system has them. */
    private fun jobs() = SendJobs(context, clock)

    private fun pending(): Map<Int, Long> = scheduler.allPendingJobs.associate { it.id to it.minLatencyMillis / 1000 }

    private fun min(m: Long) = Duration.ofMinutes(m)

    @Test
    fun oneJobWaitsAndNothingToDoLeavesNone() {
        val j = jobs()
        j.set(min(10))
        assertEquals(mapOf(a to 600L), pending())
        val job = scheduler.allPendingJobs.single()
        assertTrue(job.isPersisted)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, @Suppress("DEPRECATION") job.networkType)
        // About the same time: not written again. Another time, also from a new process: replaced.
        elapsed += 2_000
        j.set(min(10))
        assertEquals(mapOf(a to 600L), pending())
        jobs().set(min(2))
        assertEquals(mapOf(a to 120L), pending())
        j.set(null)
        assertTrue(pending().isEmpty())
    }

    @Test
    fun ensureKeepsASoonerOneAndBringsALaterOneForward() {
        val j = jobs()
        j.ensure(min(5))
        j.ensure(min(6))
        assertEquals(mapOf(a to 300L), pending())
        j.ensure(min(1))
        assertEquals(mapOf(a to 60L), pending())
    }

    @Test
    fun aJobThatMayBeStartingIsLeftAlone() {
        jobs().set(min(10))
        // Its time came and it started this process; the app runs before onStartJob.
        elapsed += 600_000
        val j = jobs()
        j.set(min(5))
        assertEquals(mapOf(a to 600L, b to 300L), pending())
        // Nothing to do: the one that may be starting stays, and ends on its own.
        j.set(null)
        assertEquals(mapOf(a to 600L), pending())
        j.set(min(5))
        j.started(a)
        j.set(min(3))
        assertEquals(mapOf(a to 600L, b to 180L), pending())
    }

    @Test
    fun theNextWakeUpIsSetWhileTheJobRuns() {
        val j = jobs()
        j.set(min(1))
        elapsed += 60_000
        j.started(a)
        j.set(min(5))
        assertEquals(setOf(a, b), pending().keys)
        j.finished(a)
        scheduler.cancel(a) // jobFinished
        assertEquals(mapOf(b to 300L), pending())
        // And back: the ids take turns.
        elapsed += 300_000
        j.started(b)
        j.set(min(7))
        assertEquals(420L, pending()[a])
    }

    @Test
    fun aJobTheSystemStillListsAfterItsRunDoesNotCountAsAWakeUp() {
        val j = jobs()
        j.set(min(1))
        elapsed += 60_000
        j.started(a)
        j.set(min(2))
        elapsed += 120_000
        j.started(b)
        j.finished(a)
        j.ensure(min(1))
        assertEquals(60L, pending()[a])
        assertEquals(min(1).toMillis(), scheduler.getPendingJob(a)!!.minLatencyMillis)
    }

    @Test
    fun jobsFromBeforeARebootDoNotHoldBackANewWakeUp() {
        jobs().set(Duration.ofHours(20))
        boot++
        elapsed = 30_000
        val j = jobs()
        j.set(min(1))
        assertEquals(setOf(72_000L, 60L), pending().values.toSet())
        // Both ids taken by jobs of unknown time: one is replaced, the app never goes without.
        boot++
        jobs().set(min(2))
        assertTrue(pending().values.contains(120L))
    }
}
