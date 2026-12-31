package io.github.asancart.android.sending

import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.Intent
import android.net.NetworkCapabilities
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.core.time.DeviceClock
import io.github.asancart.android.core.time.Moment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        // Also one Android couldn't validate: Google out of reach doesn't mean that the target is (T4.56).
        val network = job.requiredNetwork!!
        assertTrue(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertFalse("a VPN will do", network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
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

    /** The system keeps a job across a reboot by the wall clock; set back, that can be days away (API 24). */
    @Test
    fun afterARebootTheAppSetsAWakeUpOfItsOwn() = runBlocking<Unit> {
        (context as AsancartApp).container.sending.kick().join()
        assertTrue(pending().isEmpty())
        val boot = Intent(Intent.ACTION_BOOT_COMPLETED)
        val receiver = context.packageManager.queryBroadcastReceivers(Intent(boot).setPackage(context.packageName), 0)
            .single { it.activityInfo.name.startsWith("io.github.asancart") }.activityInfo.name
        (Class.forName(receiver).getDeclaredConstructor().newInstance() as BroadcastReceiver).onReceive(context, boot)
        assertEquals(listOf(SendingService.GUARD.seconds), pending().values.toList())
    }
}
