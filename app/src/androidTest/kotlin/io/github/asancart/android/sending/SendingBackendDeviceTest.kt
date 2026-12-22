package io.github.asancart.android.sending

import android.app.job.JobScheduler
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.asancart.android.AppContainer
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.BuildConfig
import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.HttpDeviceApi
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import io.github.asancart.android.core.profile.InMemoryProfileRepository
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.profile.TargetUrl
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.log.AppLog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant

/**
 * T4.4 on a device against a running backend (wt/tools/logs/T4.4-a11/e2e.sh seeds a Shop with a
 * VERIFIED Card and pairing codes and passes them as instrumentation arguments; without them each
 * test is skipped). Arguments: `sendBaseUrl` (the target as typed), `sendCardKey`, `sendCode`, and
 * for the app's own steps `sendReportId` and `sendAmount`. Every report has its own amount: the same
 * amount, Card and time again would be a DUPLICATE of the first (REQ-DEV-013).
 *
 * [queueResultsIdempotencyAndOffline] runs its own sender on the device's storage. The `app...`
 * steps use the app as installed (its Profiles, queue and send job) and leave the rest to the script:
 * a reboot, the network back, the target back, and the backend's database to check.
 */
@RunWith(AndroidJUnit4::class)
class SendingBackendDeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val baseUrl: String? = args.getString("sendBaseUrl")
    private val cardKey: String? = args.getString("sendCardKey")
    private val code: String? = args.getString("sendCode")

    private fun target() = ApiTarget.custom(TargetUrl.parse(baseUrl!!, allowHttp = BuildConfig.DEBUG) as TargetUrl.Valid)

    private fun report(id: String, keys: List<String> = listOf(cardKey!!), amount: Long = 25_000_000) =
        TransferReport(id, keys, amount, Instant.now().minusSeconds(30), reference = null)

    private fun shell(cmd: String): String {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString() }
    }

    private fun online(): Boolean = context.getSystemService(ConnectivityManager::class.java).activeNetwork != null

    /** Airplane mode, as far as the shell can set it: Wi-Fi and mobile data off. */
    private fun network(on: Boolean) {
        val v = if (on) "enable" else "disable"
        shell("svc wifi $v")
        shell("svc data $v")
        if (Build.VERSION.SDK_INT >= 30) shell("cmd connectivity airplane-mode ${if (on) "disable" else "enable"}")
        for (i in 0 until 60) {
            if (online() == on) break
            Thread.sleep(500)
        }
        assertEquals("network ${if (on) "back" else "off"}", on, online())
    }

    @Test
    fun queueResultsIdempotencyAndOffline() = runBlocking<Unit> {
        assumeTrue("no backend was prepared for this run", baseUrl != null && cardKey != null && code != null && args.getString("sendReportId") == null)
        val t = target()
        val profiles = InMemoryProfileRepository(t, newId = { "own" })
        val credentials = InMemoryCredentialStore()
        val connections = ProfileConnections(profiles, credentials, { tt, c -> HttpDeviceApi(tt.baseUrl, c, AppContainer.USER_AGENT) }, BuildConfig.VERSION_NAME, { "own" })
        val own = profiles.ensureDefaultProfile("own")
        profiles.save(own.copy(target = t))
        val paired = connections.pair(own.id, code!!, Build.MODEL)
        assertTrue(paired.toString(), paired is ApiResult.Ok)
        profiles.update(own.id) { it.copy(enabled = true, enabledAt = Instant.now(), heartbeat = HeartbeatSetting(true, 600)) }
        val jobs = object : SendJobs(context) {
            override fun set(delay: Duration?) = Unit
            override fun ensure(delay: Duration) = Unit
        }
        context.deleteDatabase("sending-backend-test.db")
        val store = CaptureStore(context, "sending-backend-test.db")
        val sending = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), BuildConfig.VERSION_NAME, clock = AndroidDeviceClock(context))

        // Two reports: one for the Shop's Card, one for a Card Key the Shop doesn't have.
        val good = "a4400000-0000-4000-8000-00000000a001"
        val unknown = "a4400000-0000-4000-8000-00000000a002"
        store.enqueue(own.id, report(good), Instant.now())
        store.enqueue(own.id, report(unknown, listOf("ck_NOTINTHISSHOP1")), Instant.now())
        sending.runDue()
        assertEquals(0, store.pendingCount(own.id))
        val results = store.sent().associateBy { it.clientReportId }
        assertEquals(ReportResult.Outcome.ACCEPTED, results[good]!!.result)
        assertEquals(ReportResult.Outcome.REJECTED, results[unknown]!!.result)
        assertEquals("UNKNOWN_CARD_KEY", results[unknown]!!.reason)
        // The periodic heartbeat went with it: interval 600, the queue was 2 long when it left or 0 after.
        assertNotNull(store.profileStates()[own.id]!!.heartbeat.lastSentAt)

        // REQ-DEV-010: the same report again (a resend after a lost answer) gets its original result.
        store.enqueue(own.id, report(good), Instant.now())
        sending.runDue()
        assertEquals(0, store.pendingCount(own.id))
        assertEquals(ReportResult.Outcome.ACCEPTED, store.sent().first { it.clientReportId == good }.result)

        // Airplane mode: the queue keeps its item and backs off; with the network back it goes.
        val offline = "a4400000-0000-4000-8000-00000000a003"
        try {
            network(on = false)
            store.enqueue(own.id, report(offline, amount = 25_000_003), Instant.now())
            sending.runDue()
            assertEquals(1, store.pendingCount(own.id))
            assertTrue(sending.queueStatus(own.id).lastError is SendError.Unreachable)
        } finally {
            network(on = true)
        }
        // The network may be up before its DNS and routes are; the app retries the same way.
        for (i in 0 until 20) {
            sending.onNetworkAvailable().join()
            if (store.pendingCount(own.id) == 0) break
            Thread.sleep(1_000)
        }
        assertEquals(0, store.pendingCount(own.id))
        assertEquals(ReportResult.Outcome.ACCEPTED, store.sent().first { it.clientReportId == offline }.result)
        store.close()
        context.deleteDatabase("sending-backend-test.db")
        Log.i(TAG, "own: accepted $good, rejected $unknown UNKNOWN_CARD_KEY, resent $good ACCEPTED, offline $offline sent after the network came back")
    }

    private val app get() = (context.applicationContext as AsancartApp).container

    /**
     * The app's own Profile for the e2e script: paired with [code], on, heartbeat every 5 minutes.
     * The script has the target answering 503, so the report it queues stays, with the send job set.
     */
    @Test
    fun appPairAndQueue() = runBlocking<Unit> {
        val reportId = args.getString("sendReportId")
        assumeTrue("not an e2e step", baseUrl != null && code != null && reportId != null && args.getString("sendStep") == "pair-and-queue")
        val p = app.profiles.profiles.value.firstOrNull { it.id == APP_PROFILE } ?: Profile(id = APP_PROFILE, name = "e2e", target = target())
        app.profiles.save(p)
        val paired = app.connections.pair(APP_PROFILE, code!!, Build.MODEL)
        assertTrue(paired.toString(), paired is ApiResult.Ok)
        app.profiles.update(APP_PROFILE) { it.copy(enabled = true, enabledAt = Instant.now()) }
        queue(reportId!!)
    }

    /** Queues [sendReportId] for the app's Profile and tries it once: offline or target down, it stays. */
    @Test
    fun appQueue() = runBlocking<Unit> {
        val reportId = args.getString("sendReportId")
        assumeTrue("not an e2e step", cardKey != null && reportId != null && args.getString("sendStep") == "queue")
        queue(reportId!!)
    }

    private suspend fun queue(reportId: String) {
        val amount = args.getString("sendAmount")!!.toLong()
        app.captureStore.enqueue(APP_PROFILE, report(reportId, amount = amount), Instant.now())
        app.sending.runDue()
        assertEquals(1, app.captureStore.pendingCount(APP_PROFILE))
        val q = app.sending.queueStatus(APP_PROFILE)
        assertNotNull(q.lastError)
        val job = pendingJobs().firstOrNull()
        assertNotNull("the send job waits", job)
        Log.i(TAG, "queued $reportId: failures ${q.failures}, next after ${q.retry?.length}, error ${q.lastError?.logFields()?.toList()}, job persisted ${job!!.isPersisted}")
    }

    private fun pendingJobs() = context.getSystemService(JobScheduler::class.java).allPendingJobs.filter { it.id in SendJobs.JOB_IDS }

    /**
     * Queues [sendReportId] as an SMS does and leaves while the target holds its answer back: the
     * instrumentation's end takes the process with it. `sendHeartbeat` on or off; the wake-up must be
     * there either way, so the script sees the report sent again without the app opened.
     */
    @Test
    fun appQueueHeld() = runBlocking<Unit> {
        val reportId = args.getString("sendReportId")
        assumeTrue("not an e2e step", cardKey != null && reportId != null && args.getString("sendStep") == "queue-held")
        val heartbeat = args.getString("sendHeartbeat") == "on"
        app.profiles.update(APP_PROFILE) { it.copy(heartbeat = HeartbeatSetting(heartbeat, 300)) }
        app.sending.runDue()
        Thread.sleep(1_500)
        Log.i(TAG, "before: heartbeat $heartbeat, pending ${app.captureStore.pendingCount(APP_PROFILE)}, jobs ${pendingJobs().map { "${it.id} in ${it.minLatencyMillis} ms" }}")
        val report = report(reportId!!, amount = args.getString("sendAmount")!!.toLong())
        app.sending.queueing { app.captureStore.enqueue(APP_PROFILE, report, Instant.now()) }
        app.sending.kick()
        Thread.sleep(6_000)
        assertEquals("the request is still held", 1, app.captureStore.pendingCount(APP_PROFILE))
        val jobs = pendingJobs()
        Log.i(TAG, "held: heartbeat $heartbeat, jobs ${jobs.map { "${it.id} in ${it.minLatencyMillis} ms" }}; the process ends now")
        assertTrue("a wake-up waits", jobs.any { it.minLatencyMillis <= SendingService.GUARD.plusSeconds(5).toMillis() })
    }

    /** REQ-APP-028: the test heartbeat of the app's Profile, as the button sends it. */
    @Test
    fun appTestSignal() = runBlocking<Unit> {
        assumeTrue("not an e2e step", args.getString("sendStep") == "test")
        val beat = app.sending.test(APP_PROFILE)
        assertTrue(beat.toString(), beat is Beat.Sent)
        Log.i(TAG, "test signal: sent at ${(beat as Beat.Sent).at}, ${beat.latencyMs} ms")
    }

    /** After the script's steps: the app's queue is empty and its items have their results. */
    @Test
    fun appQueueEmpty() {
        assumeTrue("not an e2e step", args.getString("sendStep") == "check-empty")
        assertEquals(0, app.captureStore.pendingCount(APP_PROFILE))
        val sent = app.captureStore.sent().filter { it.profileId == APP_PROFILE }
        Log.i(TAG, "app sent: ${sent.map { "${it.clientReportId} ${it.result}" }}")
        assertTrue(sent.toString(), sent.isNotEmpty() && sent.all { it.result == ReportResult.Outcome.ACCEPTED })
    }

    companion object {
        const val APP_PROFILE = "e2e-send"
        private const val TAG = "A11"
    }
}
