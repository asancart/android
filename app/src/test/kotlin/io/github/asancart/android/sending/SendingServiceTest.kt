package io.github.asancart.android.sending

import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.Bank
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.HeartbeatRequest
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import io.github.asancart.android.core.profile.InMemoryProfileRepository
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.queue.Flush
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.log.AppLog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant
import java.util.Collections
import kotlin.random.Random

/** T4.4 on the app's real storage: queue per target, backoff, heartbeat, test, revoked (REQ-APP-013, -028, -030). */
@RunWith(RobolectricTestRunner::class)
class SendingServiceTest {
    private val context = RuntimeEnvironment.getApplication()
    private var now = Instant.parse("2026-12-15T08:00:00Z")
    private val target = ApiTarget.platform("http://10.0.2.2:8080")

    private val profiles = InMemoryProfileRepository(target).apply {
        save(
            Profile(
                id = "p1",
                name = "p",
                target = target,
                connection = Connection("dev1", "phone", ShopRef("s", "shop"), listOf(Card("c1", "ck_melli", "6037 99•• •••• 4821", "melli")), listOf(Bank("melli", "ملی", emptyList()))),
                cardBindings = listOf(CardBinding("700717", "melli-account", listOf("ck_melli"))),
                heartbeat = HeartbeatSetting(true, 300),
                enabled = true,
                enabledAt = now.minusSeconds(3600),
            ),
        )
    }
    private val credentials = InMemoryCredentialStore().apply { put("p1", "dvc_test") }

    /** The target: every reports batch and heartbeat it got, and what it answers next. */
    private inner class Target : DeviceApi by StubDeviceApi() {
        val batches: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
        val beats: MutableList<HeartbeatRequest> = Collections.synchronizedList(mutableListOf())
        var reportsAnswer: ((List<TransferReport>) -> ApiResult<List<ReportResult>>)? = null
        var beatAnswer: ApiResult<Unit> = ApiResult.Ok(Unit)

        override suspend fun submitReports(reports: List<TransferReport>): ApiResult<List<ReportResult>> {
            batches += reports.map { it.clientReportId }
            return reportsAnswer?.invoke(reports) ?: ApiResult.Ok(reports.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) })
        }

        override suspend fun heartbeat(request: HeartbeatRequest): ApiResult<Unit> {
            beats += request
            return beatAnswer
        }
    }

    private val api = Target()

    private class Jobs : SendJobs(RuntimeEnvironment.getApplication()) {
        val wakes = mutableListOf<Instant?>()

        override fun schedule(at: Instant?, now: Instant) {
            wakes += at
        }
    }

    private val jobs = Jobs()
    private val connections = ProfileConnections(profiles, credentials, { _, _ -> api }, "0.1.0", { "p" }, clock = { now })

    private val mid = object : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextDouble() = 0.5
    }

    private fun service(store: CaptureStore) = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = { now }, random = mid)

    private fun report(i: Int) = TransferReport("00000000-0000-4000-8000-%012d".format(i), listOf("ck_melli"), 25_000_000L + i, now.minusSeconds(60))

    private fun CaptureStore.queue(vararg ids: Int) = ids.forEach { enqueue("p1", report(it), now) }

    @Test
    fun queuedReportsGoOnceWithTheirResultsAndAHeartbeatGoesWithThem() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1, 2) }
        val s = service(store)
        s.runDue()
        s.runDue()
        assertEquals(listOf(listOf(report(1).clientReportId, report(2).clientReportId)), api.batches)
        assertEquals(0, store.pendingCount("p1"))
        assertEquals(listOf(report(2).clientReportId, report(1).clientReportId).toSet(), s.sent.value.map { it.clientReportId }.toSet())
        assertEquals(1, api.beats.size)
        assertEquals(HeartbeatRequest(300, "0.1.0", 0, null), api.beats.single())
        assertEquals(now, s.states.value["p1"]!!.lastHeartbeatAt)
        // Next wake-up: the next heartbeat; the queue is empty.
        assertEquals(now.plusSeconds(300), jobs.wakes.last())
    }

    @Test
    fun withoutANetworkTheQueueStaysAndBacksOffThenFlushesWhenTheNetworkReturns() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        val s = service(store)
        api.reportsAnswer = { ApiResult.Unreachable("UnknownHostException") }
        api.beatAnswer = ApiResult.Unreachable("UnknownHostException")
        s.runDue()
        assertEquals(1, store.pendingCount("p1"))
        val q = s.queueStatus("p1")
        assertEquals(1, q.failures)
        assertEquals(now.plusSeconds(30), q.nextAttemptAt)
        assertEquals(SendError.Unreachable("UnknownHostException"), q.lastError)
        assertEquals(now.plusSeconds(30), jobs.wakes.last())

        // Before the backoff ends nothing is tried.
        s.runDue()
        assertEquals(1, api.batches.size)

        api.reportsAnswer = null
        api.beatAnswer = ApiResult.Ok(Unit)
        s.onNetworkAvailable().join()
        assertEquals(2, api.batches.size)
        // REQ-DEV-010: the resend keeps its client_report_id.
        assertEquals(api.batches[0], api.batches[1])
        assertEquals(0, store.pendingCount("p1"))
        assertNull(s.queueStatus("p1").lastError)
    }

    @Test
    fun theQueueSurvivesARestartAndGoesOnceAfterIt() = runBlocking<Unit> {
        context.deleteDatabase("t44-restart.db")
        val first = CaptureStore(context, "t44-restart.db").apply { queue(1, 2, 3) }
        api.reportsAnswer = { ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") }
        service(first).runDue()
        first.close()

        api.reportsAnswer = null
        now = now.plusSeconds(3600)
        val again = CaptureStore(context, "t44-restart.db")
        assertEquals(3, again.pendingCount("p1"))
        assertEquals(1, again.profileStates()["p1"]!!.queue.failures)
        service(again).runDue()
        assertEquals(0, again.pendingCount("p1"))
        assertEquals(2, api.batches.size)
        assertEquals(api.batches[0], api.batches[1])
        again.close()
        context.deleteDatabase("t44-restart.db")
    }

    @Test
    fun aRejectedReportLeavesTheQueueWithItsReason() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        api.reportsAnswer = { b -> ApiResult.Ok(b.map { ReportResult(it.clientReportId, ReportResult.Outcome.REJECTED, "UNKNOWN_CARD_KEY") }) }
        val s = service(store)
        s.runDue()
        assertEquals(0, store.pendingCount("p1"))
        val sent = s.sent.value.single()
        assertEquals(ReportResult.Outcome.REJECTED, sent.result)
        assertEquals("UNKNOWN_CARD_KEY", sent.reason)
        assertEquals(25_000_001L, sent.amount)
    }

    @Test
    fun a401StopsSendingAndHeartbeatsKeepsTheQueueAndTryAgainFlushesIt() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        val s = service(store)
        api.reportsAnswer = { ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "") }
        s.runDue()
        assertTrue(profiles.profiles.value.single().revoked)
        assertEquals(Flush.Stop.REVOKED, s.queueStatus("p1").stopped)
        // The heartbeat after the 401 in the same run isn't sent: the Profile is revoked by then.
        assertTrue(api.beats.isEmpty())
        assertEquals(null, jobs.wakes.last())

        now = now.plusSeconds(3600)
        s.runDue()
        assertEquals(1, api.batches.size)
        assertTrue(api.beats.isEmpty())
        assertEquals(1, store.pendingCount("p1"))

        // «دوباره امتحان کن»: one heartbeat; on success the revoked state clears and the queue flushes.
        api.reportsAnswer = null
        val beat = s.test("p1")
        assertTrue(beat is Beat.Sent && beat.wasRevoked)
        assertFalse(profiles.profiles.value.single().revoked)
        s.runDue()
        assertEquals(0, store.pendingCount("p1"))
        assertEquals(2, api.batches.size)
    }

    @Test
    fun theTestSendsOneHeartbeatAndNeverAReport() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        // The switch is off: nothing is sent on its own, but the test still checks the connection.
        profiles.setEnabled("p1", false)
        val s = service(store)
        s.runDue()
        assertTrue(api.batches.isEmpty())
        assertTrue(api.beats.isEmpty())
        val beat = s.test("p1")
        assertTrue(beat is Beat.Sent)
        assertEquals(1, api.beats.size)
        // Periodic heartbeats are off with the switch, so the test says monitoring is off (REQ-DEV-022).
        assertEquals(0, api.beats.single().intervalSec)
        assertEquals(1, store.pendingCount("p1"))
        assertTrue(api.batches.isEmpty())
        assertEquals(null, jobs.wakes.last())
    }

    @Test
    fun theTestShowsTheExactError() = runBlocking<Unit> {
        val s = service(CaptureStore(context, null))
        api.beatAnswer = ApiResult.Error(429, ErrorCode.RATE_LIMITED, "تعداد درخواست", retryAfterSec = 30)
        assertEquals(Beat.Failed(SendError.Answer(429, ErrorCode.RATE_LIMITED, "تعداد درخواست", 30)), s.test("p1"))
        assertEquals(now, s.states.value["p1"]!!.heartbeatFailedAt)
    }

    @Test
    fun aFailedHeartbeatIsTriedAgainAfterAMinuteAndThenAtItsInterval() = runBlocking<Unit> {
        val s = service(CaptureStore(context, null))
        api.beatAnswer = ApiResult.Unreachable("ConnectException")
        s.runDue()
        assertEquals(now.plusSeconds(60), jobs.wakes.last())
        now = now.plusSeconds(30)
        s.runDue()
        assertEquals(1, api.beats.size)
        now = now.plusSeconds(30)
        api.beatAnswer = ApiResult.Ok(Unit)
        s.runDue()
        assertEquals(2, api.beats.size)
        assertEquals(now.plusSeconds(300), jobs.wakes.last())
    }

    @Test
    fun aLostCredentialMakesNoCall() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        credentials.delete("p1")
        val s = service(store)
        s.runDue()
        assertTrue(api.batches.isEmpty())
        assertTrue(api.beats.isEmpty())
        assertEquals(Flush.Stop.CREDENTIAL_LOST, s.queueStatus("p1").stopped)
        assertEquals(null, jobs.wakes.last())
    }

    @Test
    fun removingAProfileDropsItsSendState() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        api.reportsAnswer = { ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") }
        service(store).runDue()
        assertTrue(store.profileStates().containsKey("p1"))
        store.deleteProfileData("p1")
        assertTrue(store.profileStates().isEmpty())
        assertEquals(0, store.pendingCount("p1"))
        assertTrue(store.sent().isEmpty())
    }

    @Test
    fun anInstallWithTheFirstStoreKeepsItsQueueAndSendsIt() = runBlocking<Unit> {
        // The queue as T4.2 left it (CaptureStore version 1, no send tables).
        context.deleteDatabase("t44-v1.db")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("t44-v1.db").apply { parentFile?.mkdirs() }, null).use { db ->
            db.execSQL(
                "CREATE TABLE outgoing (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, card_keys TEXT NOT NULL, " +
                    "amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, reference TEXT, created_at INTEGER NOT NULL)",
            )
            db.execSQL("INSERT INTO outgoing VALUES ('${report(1).clientReportId}', 'p1', 'ck_melli', 25000001, ${now.toEpochMilli()}, NULL, ${now.toEpochMilli()})")
            db.version = 1
        }
        val store = CaptureStore(context, "t44-v1.db")
        assertEquals(1, store.pendingCount("p1"))
        service(store).runDue()
        assertEquals(listOf(listOf(report(1).clientReportId)), api.batches)
        assertEquals(ReportResult.Outcome.ACCEPTED, store.sent().single().result)
        store.close()
        context.deleteDatabase("t44-v1.db")
    }

    @Test
    fun aProfileRevokedWhileTheAppRunsIsNotifiedOnce() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        val told = Collections.synchronizedList(mutableListOf<String>())
        val s = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = { now }, random = mid, onRevoked = { told += it.id })
        s.start()
        api.reportsAnswer = { ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "") }
        s.runDue()
        for (i in 0 until 100) if (told.isEmpty()) Thread.sleep(20)
        now = now.plusSeconds(3600)
        s.runDue()
        Thread.sleep(300)
        assertEquals(listOf("p1"), told)
        // The notification itself, under Robolectric: posted on the connection channel.
        RevokeNotifier(context).notify(profiles.profiles.value.single())
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        assertEquals(1, org.robolectric.Shadows.shadowOf(nm).allNotifications.size)
    }
}
