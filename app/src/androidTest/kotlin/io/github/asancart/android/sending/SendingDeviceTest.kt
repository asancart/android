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
import org.junit.Assert.assertNull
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
        scheduler.cancel(SendJobs.JOB_ID)
        (context.applicationContext as AsancartApp).container.sending.kick()
    }

    @Test
    fun theSendJobIsPersistedAndWaitsForANetwork() {
        val jobs = SendJobs(context)
        val now = Instant.now()
        jobs.schedule(now.plus(Duration.ofMinutes(10)), now)
        val job = scheduler.getPendingJob(SendJobs.JOB_ID)
        assertNotNull(job)
        assertTrue(job!!.isPersisted)
        if (Build.VERSION.SDK_INT >= 28) assertNotNull(job.requiredNetwork) else assertEquals(JobInfo.NETWORK_TYPE_ANY, @Suppress("DEPRECATION") job.networkType)
        assertTrue(job.minLatencyMillis in Duration.ofMinutes(9).toMillis()..Duration.ofMinutes(10).toMillis())
        assertEquals(SendJobService::class.java.name, job.service.className)

        // About the same time again: left as it is, so a burst of SMS doesn't keep pushing it back.
        jobs.schedule(now.plus(Duration.ofMinutes(10)).plusSeconds(1), now.plusSeconds(1))
        assertEquals(job.minLatencyMillis, scheduler.getPendingJob(SendJobs.JOB_ID)!!.minLatencyMillis)

        // While the job runs nothing replaces it (rescheduling would stop it); afterwards it may.
        jobs.started()
        jobs.schedule(now.plusSeconds(5), now)
        assertEquals(job.minLatencyMillis, scheduler.getPendingJob(SendJobs.JOB_ID)!!.minLatencyMillis)
        jobs.finished()
        jobs.schedule(now.plusSeconds(5), now)
        assertTrue(scheduler.getPendingJob(SendJobs.JOB_ID)!!.minLatencyMillis <= 5_000)

        // Nothing to send: no job.
        jobs.schedule(null, now)
        assertNull(scheduler.getPendingJob(SendJobs.JOB_ID))
    }

    @Test
    fun theQueueOnTheDeviceSendsOnceAndKeepsItsItemsOnFailure() = runBlocking {
        context.deleteDatabase(db)
        val target = ApiTarget.platform("http://10.0.2.2:8080")
        val profiles = InMemoryProfileRepository(target).apply {
            save(Profile(id = "p1", name = "p", target = target, connection = Connection("dev1", "phone", ShopRef("s", "shop"), emptyList(), emptyList()), heartbeat = HeartbeatSetting(false, 300), enabled = true))
        }
        val credentials = InMemoryCredentialStore().apply { put("p1", "dvc_test") }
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
            override fun schedule(at: Instant?, now: Instant) = Unit
        }
        val store = CaptureStore(context, db)
        val ids = (1..3).map { UUID.randomUUID().toString() }
        ids.forEach { store.enqueue("p1", TransferReport(it, listOf("ck_melli"), 25_000_000, Instant.now()), Instant.now()) }
        val sending = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0")

        sending.runDue()
        assertEquals(3, store.pendingCount("p1"))
        assertEquals(SendError.Unreachable("ConnectException"), sending.queueStatus("p1").lastError)

        // The store as after a restart: the queue and its retry state are on disk.
        store.close()
        val again = CaptureStore(context, db)
        assertEquals(3, again.pendingCount("p1"))
        assertEquals(1, again.profileStates()["p1"]!!.queue.failures)

        down = false
        val after = SendingService(again, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0")
        after.onNetworkAvailable().join()
        assertEquals(0, again.pendingCount("p1"))
        assertEquals(listOf(ids, ids), batches)
        after.runDue()
        assertEquals(2, batches.size)
        assertEquals(ids.toSet(), again.sent().map { it.clientReportId }.toSet())
        again.close()
    }
}
