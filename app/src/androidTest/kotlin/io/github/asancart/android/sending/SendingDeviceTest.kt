package io.github.asancart.android.sending

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.HeartbeatRequest
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import io.github.asancart.android.core.profile.InMemoryProfileRepository
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.log.AppLog
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * T4.4 on a device without a backend: the send job in the framework's JobScheduler (kept across a
 * reboot, waiting for a network) and the queue in the app's SQLite, with a fake target.
 */
@RunWith(AndroidJUnit4::class)
class SendingDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val db = "sending-device-test.db"

    @After
    fun clean() {
        context.deleteDatabase(db)
        // Back to the app's own wake-up.
        SendJobs.JOB_IDS.forEach(scheduler::cancel)
        runBlocking { (context.applicationContext as AsancartApp).container.sending.kick().join() }
    }

    /**
     * The app runs in this process too, and a run of its own with nothing to send takes every wake-up
     * away: wait until the runs it has started (at its start, for the network) are over.
     */
    private fun noJobs() = runBlocking {
        (context.applicationContext as AsancartApp).container.sending.kick().join()
        SendJobs.JOB_IDS.forEach(scheduler::cancel)
    }

    private fun pending() = scheduler.allPendingJobs.filter { it.id in SendJobs.JOB_IDS }

    @Test
    fun theSendJobIsPersistedAndWaitsForANetwork() {
        noJobs()
        val jobs = SendJobs(context)
        jobs.set(Duration.ofMinutes(10))
        val job = pending().single()
        assertTrue(job.isPersisted)
        if (Build.VERSION.SDK_INT >= 28) assertNotNull(job.requiredNetwork) else assertEquals(JobInfo.NETWORK_TYPE_NONE, @Suppress("DEPRECATION") job.networkType)
        assertEquals(Duration.ofMinutes(10).toMillis(), job.minLatencyMillis)
        assertEquals(SendJobService::class.java.name, job.service.className)

        // About the same time again: left as it is, so a burst of SMS doesn't write it again and again.
        jobs.set(Duration.ofMinutes(10).plusSeconds(2))
        assertEquals(job.minLatencyMillis, pending().single().minLatencyMillis)

        // While it runs, the next one is set beside it, never in its place.
        jobs.started(job.id)
        jobs.set(Duration.ofMinutes(5))
        assertEquals(SendJobs.JOB_IDS.toSet(), pending().map { it.id }.toSet())
        assertEquals(job.minLatencyMillis, scheduler.getPendingJob(job.id)!!.minLatencyMillis)
        jobs.finished(job.id)
        scheduler.cancel(job.id)

        // A new process reads what is set; nothing to send: no job.
        SendJobs(context).ensure(Duration.ofMinutes(6))
        assertEquals(Duration.ofMinutes(5).toMillis(), pending().single().minLatencyMillis)
        SendJobs(context).set(null)
        assertTrue(pending().isEmpty())
    }

    /** The system's own start of the job, in this process: the run ends it and leaves the next wake-up. */
    @Test
    fun aJobThatFiresRunsAndIsNeverReplacedWhileItRuns() {
        noJobs()
        val app = (context.applicationContext as AsancartApp).container
        app.sendJobs.set(Duration.ofSeconds(2))
        val id = pending().single().id
        // Nothing is paired here, so its run finds nothing to send and takes away every wake-up.
        for (i in 0 until 90) {
            if (pending().isEmpty()) break
            Thread.sleep(1_000)
        }
        assertTrue("job $id still there: ${pending().map { it.id }}", pending().isEmpty())
    }

    @Test
    fun theQueueOnTheDeviceSendsOnceAndKeepsItsItemsOnFailure() = runBlocking {
        context.deleteDatabase(db)
        val target = ApiTarget.platform("http://10.0.2.2:8080")
        val profiles = InMemoryProfileRepository(target).apply {
            save(Profile(id = "p1", name = "p", target = target, connection = Connection("dev1", "phone", ShopRef("s", "shop"), emptyList(), emptyList()), heartbeat = HeartbeatSetting(false, 300), enabled = true))
        }
        val credentials = InMemoryCredentialStore().apply { put("p1", target.baseUrl, "dev1", "dvc_test") }
        val batches = mutableListOf<List<String>>()
        var down = true
        val api = object : DeviceApi by StubDeviceApi() {
            override suspend fun submitReports(reports: List<TransferReport>): ApiResult<List<ReportResult>> {
                batches += reports.map { it.clientReportId }
                return if (down) ApiResult.Unreachable("ConnectException") else ApiResult.Ok(reports.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) })
            }

            override suspend fun heartbeat(request: HeartbeatRequest): ApiResult<Unit> = ApiResult.Ok(Unit)
        }
        val connections = ProfileConnections(profiles, credentials, { _, _ -> api }, "0.1.0", { "p" })
        val jobs = object : SendJobs(context) {
            override fun set(delay: Duration?) = Unit
            override fun ensure(delay: Duration) = Unit
        }
        val store = CaptureStore(context, db)
        val ids = (1..3).map { UUID.randomUUID().toString() }
        ids.forEach { store.enqueue("p1", TransferReport(it, listOf("ck_melli"), 25_000_000, Instant.now()), Instant.now()) }
        val sending = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = AndroidDeviceClock(context))

        sending.runDue()
        assertEquals(3, store.pendingCount("p1"))
        assertEquals(SendError.Unreachable("ConnectException"), sending.queueStatus("p1").lastError)

        // The store as after a restart: the queue and its retry state are on disk.
        store.close()
        val again = CaptureStore(context, db)
        assertEquals(3, again.pendingCount("p1"))
        assertEquals(1, again.profileStates()["p1"]!!.queue.failures)

        down = false
        val after = SendingService(again, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = AndroidDeviceClock(context))
        after.onNetworkAvailable().join()
        assertEquals(0, again.pendingCount("p1"))
        assertEquals(listOf(ids, ids), batches)
        after.runDue()
        assertEquals(2, batches.size)
        assertEquals(ids.toSet(), again.sent().map { it.clientReportId }.toSet())
        again.close()
    }
}
