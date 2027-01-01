package io.github.asancart.android.sending

import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.capture.ProfileSendState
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
import io.github.asancart.android.core.queue.QueueStatus
import io.github.asancart.android.core.time.DeviceClock
import io.github.asancart.android.core.time.Moment
import io.github.asancart.android.core.time.Wait
import java.time.Duration
import java.time.Instant
import java.util.Collections
import kotlin.random.Random

/** T4.4 on the app's real storage: queue per target, backoff, heartbeat, test, revoked (REQ-APP-013, -028, -030). */
@RunWith(RobolectricTestRunner::class)
class SendingServiceTest {
    private val context = RuntimeEnvironment.getApplication()
    private var now = Instant.parse("2026-12-15T08:00:00Z")
    private var elapsedMs = 10_000_000L
    private var boot = 3
    private val clock = DeviceClock { Moment(now, elapsedMs, boot) }

    private fun pass(seconds: Long) {
        now = now.plusSeconds(seconds)
        elapsedMs += seconds * 1000
    }

    /** The phone's wall clock is set to another time; nothing else changes. */
    private fun setClock(shift: Duration) {
        now = now.plus(shift)
    }

    private fun reboot() {
        boot++
        elapsedMs = 20_000
    }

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
    private val credentials = InMemoryCredentialStore().apply { put("p1", target.baseUrl, "dev1", "dvc_test") }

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
        val wakes = mutableListOf<Duration?>()

        override fun set(delay: Duration?) {
            wakes += delay
        }

        override fun ensure(delay: Duration) {
            wakes += delay
        }
    }

    private val jobs = Jobs()
    private val connections = ProfileConnections(profiles, credentials, { _, _ -> api }, "0.1.0", { "p" }, clock = { now })

    private val mid = object : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextDouble() = 0.5
    }

    private fun service(store: CaptureStore) = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid)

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
        assertEquals(now, s.states.value["p1"]!!.heartbeat.lastSentAt)
        // Next wake-up: the next heartbeat; the queue is empty.
        assertEquals(Duration.ofSeconds(300), jobs.wakes.last())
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
        assertEquals(Wait(clock.now(), Duration.ofSeconds(30)), q.retry)
        assertEquals(SendError.Unreachable("UnknownHostException"), q.lastError)
        assertEquals(Duration.ofSeconds(30), jobs.wakes.last())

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
        pass(3600)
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

        pass(3600)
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
        assertEquals(SendError.Answer(429, ErrorCode.RATE_LIMITED, "تعداد درخواست", 30), s.states.value["p1"]!!.heartbeat.error)
    }

    /** Runs at each wake-up the app asks for; how long it slept before each run after the first. */
    private suspend fun SendingService.runAtWakes(times: Int): List<Long> = (1..times).map {
        runDue()
        val wake = jobs.wakes.last()!!
        pass(wake.seconds)
        wake.seconds
    }

    @Test
    fun aFailedHeartbeatBacksOffUpToItsIntervalAndGoesOnAsUsualAfterASuccess() = runBlocking<Unit> {
        val s = service(CaptureStore(context, null))
        api.beatAnswer = ApiResult.Error(503, ErrorCode.HTTP_ERROR, "")
        assertEquals(listOf(30L, 60, 120, 240, 250, 250), s.runAtWakes(6))
        assertEquals(6, api.beats.size)
        api.beatAnswer = ApiResult.Ok(Unit)
        assertEquals(listOf(300L, 300), s.runAtWakes(2))
    }

    @Test
    fun aFailedHeartbeatWaitsItsRetryAfterUpToFiveMinutes() = runBlocking<Unit> {
        val s = service(CaptureStore(context, null))
        api.beatAnswer = ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 900)
        s.runDue()
        assertEquals(Duration.ofSeconds(300), jobs.wakes.last())
        pass(299)
        s.runDue()
        assertEquals(1, api.beats.size)
        pass(1)
        s.runDue()
        assertEquals(2, api.beats.size)
    }

    @Test
    fun aHeartbeatIsDueOnTimeWhenTheClockIsSetBackOrForward() = runBlocking<Unit> {
        for (shift in listOf(Duration.ofDays(-1), Duration.ofDays(1))) {
            val s = service(CaptureStore(context, null))
            api.beats.clear()
            s.runDue()
            setClock(shift)
            pass(200)
            s.runDue()
            assertEquals("shift $shift", 1, api.beats.size)
            assertEquals(Duration.ofSeconds(100), jobs.wakes.last())
            pass(100)
            s.runDue()
            assertEquals("shift $shift", 2, api.beats.size)
        }
    }

    @Test
    fun aQueueRetriesOnTimeWhenTheClockIsSetBackOrForwardNewReportsToo() = runBlocking<Unit> {
        for (shift in listOf(Duration.ofDays(-1), Duration.ofDays(1))) {
            val store = CaptureStore(context, null).apply { queue(1) }
            val s = service(store)
            api.batches.clear()
            api.reportsAnswer = { ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") }
            s.runDue()
            setClock(shift)
            api.reportsAnswer = null
            store.queue(2)
            s.kick().join()
            assertEquals("shift $shift", 1, api.batches.size)
            assertEquals(Duration.ofSeconds(30), jobs.wakes.last())
            pass(30)
            s.kick().join()
            assertEquals("shift $shift", 2, api.batches.size)
            assertEquals(0, store.pendingCount("p1"))
        }
    }

    @Test
    fun waitsGoOnAcrossARebootAndAClockSetBackMeanwhileCostsOneMoreWaitAtMost() = runBlocking<Unit> {
        context.deleteDatabase("t44-reboot.db")
        for (shift in listOf(Duration.ZERO, Duration.ofDays(-1), Duration.ofDays(1))) {
            val first = CaptureStore(context, "t44-reboot.db").apply { queue(1) }
            api.batches.clear()
            api.beats.clear()
            api.reportsAnswer = { ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 280) }
            service(first).runDue()
            first.close()

            pass(100)
            reboot()
            setClock(shift)
            api.reportsAnswer = null
            val again = CaptureStore(context, "t44-reboot.db")
            val s = service(again)
            s.runDue()
            // The clock tells 100 s have passed, or nothing (set back), or a day (set forward).
            assertEquals("shift $shift", if (shift > Duration.ZERO) 2 else 1, api.batches.size)
            // Set back once more in this boot: the wait goes on as it was.
            setClock(Duration.ofDays(-2))
            pass(if (shift.isZero) 500 else 600)
            s.runDue()
            assertEquals("shift $shift", 2, api.batches.size)
            // The heartbeat (every 300 s) went at the start and after the reboot's clock let it, then at its interval.
            assertEquals("shift $shift", if (shift > Duration.ZERO) 3 else 2, api.beats.size)
            assertEquals(0, again.pendingCount("p1"))
            again.close()
            context.deleteDatabase("t44-reboot.db")
        }
    }

    @Test
    fun aHugeRetryAfterIsCappedAndTheNextProfileStillSends() = runBlocking<Unit> {
        val other = Target()
        profiles.save(profiles.profiles.value.single().copy(id = "p2", name = "q", connection = profiles.profiles.value.single().connection!!.copy(deviceId = "dev2")))
        credentials.put("p2", target.baseUrl, "dev2", "dvc_two")
        val both = ProfileConnections(profiles, credentials, { _, c -> if (c == "dvc_two") other else api }, "0.1.0", { "p" }, clock = { now })
        for (retryAfter in listOf(1_000_000_000L, 9_200_000_000_000_000, 100_000_000_000_000_000, Long.MAX_VALUE)) {
            other.batches.clear()
            val store = CaptureStore(context, null).apply { queue(1) }
            store.enqueue("p2", report(2), now)
            api.reportsAnswer = { ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = retryAfter) }
            api.beatAnswer = ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = retryAfter)
            val s = SendingService(store, profiles, both, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid)
            s.runDue()
            assertEquals(Duration.ofMinutes(5), s.queueStatus("p1").retry!!.length)
            assertEquals(Duration.ofMinutes(5), s.states.value["p1"]!!.heartbeat.retry!!.length)
            assertEquals(1, other.batches.size)
            assertEquals(0, store.pendingCount("p2"))
        }
    }

    @Test
    fun aProfileWhoseSendingThrowsBacksOffAndTheOthersStillSend() = runBlocking<Unit> {
        val other = Target()
        profiles.save(profiles.profiles.value.single().copy(id = "p2", name = "q", connection = profiles.profiles.value.single().connection!!.copy(deviceId = "dev2")))
        credentials.put("p2", target.baseUrl, "dev2", "dvc_two")
        val both = ProfileConnections(profiles, credentials, { _, c -> if (c == "dvc_two") other else api }, "0.1.0", { "p" }, clock = { now })
        val store = CaptureStore(context, null).apply { queue(1) }
        store.enqueue("p2", report(2), now)
        api.reportsAnswer = { error("broken") }
        val s = SendingService(store, profiles, both, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid)
        s.runDue()
        assertEquals(1, store.pendingCount("p1"))
        assertEquals(Duration.ofSeconds(30), s.queueStatus("p1").retry!!.length)
        assertEquals(1, api.beats.size)
        assertEquals(0, store.pendingCount("p2"))
        assertEquals(1, other.beats.size)
        assertEquals(Duration.ofSeconds(30), jobs.wakes.last())
    }

    @Test
    fun aFullDiskBacksOffAndResendsTheSameReportsOnceThereIsRoom() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1, 2) }
        val s = service(store)
        store.writableDatabase.execSQL("PRAGMA query_only = ON")
        // The target takes the batch each time, but the phone can't take it off its queue.
        assertEquals(listOf(30L, 60, 120), s.runAtWakes(3))
        assertEquals(3, api.batches.size)
        assertEquals(1, api.batches.distinct().size)
        assertEquals(2, store.pendingCount("p1"))
        // Heartbeats keep their own pace: the state is kept in memory meanwhile.
        assertEquals(1, api.beats.size)

        store.writableDatabase.execSQL("PRAGMA query_only = OFF")
        s.runDue()
        assertEquals(4, api.batches.size)
        assertEquals(1, api.batches.distinct().size)
        assertEquals(0, store.pendingCount("p1"))
        assertEquals(2, store.sent().size)
        assertEquals(QueueStatus(), store.profileStates()["p1"]!!.queue)
        pass(3600)
        s.runDue()
        assertEquals(4, api.batches.size)
    }

    @Test
    fun aWakeUpIsSetBeforeAReportIsQueuedAndBeforeItIsSent() = runBlocking<Unit> {
        profiles.update("p1") { it.copy(heartbeat = HeartbeatSetting(false, 300)) }
        val store = CaptureStore(context, null)
        val s = service(store)
        s.runDue()
        assertNull(jobs.wakes.last())

        s.queueing {
            assertEquals(SendingService.GUARD, jobs.wakes.last())
            store.queue(1)
        }
        jobs.wakes.clear()
        // The process can end at any point of the request: the wake-up is there.
        api.reportsAnswer = { b ->
            assertEquals(listOf(SendingService.GUARD), jobs.wakes)
            ApiResult.Ok(b.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) })
        }
        s.runDue()
        assertEquals(0, store.pendingCount("p1"))
        assertNull(jobs.wakes.last())
    }

    @Test
    fun aRunThatEndsDoesNotDropTheWakeUpOfAReportBeingQueued() = runBlocking<Unit> {
        profiles.update("p1") { it.copy(heartbeat = HeartbeatSetting(false, 300)) }
        val store = CaptureStore(context, null)
        val s = service(store)
        var run: kotlinx.coroutines.Job? = null
        s.queueing {
            run = s.kick()
            Thread.sleep(300)
            // The run can't set "nothing to send" until the report is on disk.
            assertEquals(SendingService.GUARD, jobs.wakes.last())
            store.queue(1)
        }
        run!!.join()
        assertTrue(jobs.wakes.subList(0, jobs.wakes.size - 1).all { it != null })
        assertEquals(1, api.batches.size)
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

    /** qa-91 S4: reports and heartbeats, the Profile now naming another service than the one that issued the credential. */
    @Test
    fun noReportOrHeartbeatCarriesACredentialToAnotherService() = runBlocking<Unit> {
        val sentTo = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val connections = ProfileConnections(profiles, credentials, { t, c -> api.also { sentTo += t.baseUrl to c } }, "0.1.0", { "p" }, clock = { now })
        profiles.update("p1") { it.copy(target = ApiTarget(ApiTarget.Kind.CUSTOM, "https://pay.example.com")) }
        val s = SendingService(CaptureStore(context, null).apply { queue(1) }, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid)
        s.runDue()
        assertTrue(sentTo.toString(), sentTo.none { it.second != null })
        assertTrue(api.batches.isEmpty() && api.beats.isEmpty())
        assertEquals(Flush.Stop.CREDENTIAL_LOST, s.queueStatus("p1").stopped)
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
    fun aHeartbeatThatGetsThroughEndsTheQueuesBackoffButNotARetryAfter() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        val s = service(store)
        // The reports went wrong six times in a row: half an hour to wait. The heartbeat is due.
        val start = clock.now()
        store.setSendState("p1", ProfileSendState(queue = QueueStatus(6, Wait(start, Duration.ofMinutes(30)), SendError.Answer(503, ErrorCode.HTTP_ERROR, ""))))
        s.runDue()
        assertEquals(1, api.beats.size)
        assertEquals(listOf(listOf(report(1).clientReportId)), api.batches)
        assertEquals(0, store.pendingCount("p1"))

        // A Retry-After the target asked for still runs: the queue keeps it.
        store.queue(2)
        store.setSendState("p1", ProfileSendState(queue = QueueStatus(1, Wait(clock.now(), Duration.ofSeconds(280)), SendError.Answer(429, ErrorCode.RATE_LIMITED, "", 280))))
        pass(100)
        s.test("p1")
        s.runDue()
        assertEquals(1, api.batches.size)
        assertEquals(Duration.ofSeconds(180), s.queueStatus("p1").retry!!.remaining(clock.now()))

        // The test heartbeat ends a backoff too.
        store.setSendState("p1", ProfileSendState(queue = QueueStatus(5, Wait(clock.now(), Duration.ofMinutes(16)), SendError.Unreachable("ConnectException"))))
        s.test("p1")
        s.runDue()
        assertEquals(2, api.batches.size)
        assertEquals(0, store.pendingCount("p1"))
    }

    /** profile_state as 53708e6 made it in version 2, with a queued report and a wait by the wall clock a day ahead. */
    private fun versionTwoOf53708e6(name: String) = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name).apply { parentFile?.mkdirs() }, null).use { db ->
        firstTables(db)
        db.execSQL(
            "CREATE TABLE profile_state (profile_id TEXT PRIMARY KEY, failures INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER, " +
                "last_error TEXT, stopped TEXT, last_sms_at INTEGER, last_heartbeat_at INTEGER, heartbeat_failed_at INTEGER, heartbeat_error TEXT)",
        )
        val ahead = now.plusSeconds(86_400).toEpochMilli()
        db.execSQL("INSERT INTO profile_state VALUES ('p1', 4, $ahead, 'U\u001FConnectException', NULL, ${now.toEpochMilli()}, $ahead, $ahead, NULL)")
        db.version = 2
    }

    private fun firstTables(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("CREATE TABLE unparsed (id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, sender TEXT NOT NULL, body TEXT NOT NULL, received_at INTEGER NOT NULL, reason TEXT NOT NULL, template_name TEXT, templates_tried TEXT NOT NULL)")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE seen (fingerprint TEXT NOT NULL, received_at INTEGER NOT NULL)")
        db.execSQL(
            "CREATE TABLE outgoing (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, card_keys TEXT NOT NULL, " +
                "amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, reference TEXT, created_at INTEGER NOT NULL)",
        )
        db.execSQL("INSERT INTO outgoing VALUES ('${report(1).clientReportId}', 'p1', 'ck_melli', 25000001, ${now.toEpochMilli()}, NULL, ${now.toEpochMilli()})")
        db.execSQL("INSERT INTO outgoing VALUES ('${report(2).clientReportId}', 'p1', 'ck_melli', 25000002, ${now.toEpochMilli()}, NULL, ${now.toEpochMilli() + 1})")
        db.execSQL(
            "CREATE TABLE sent (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, amount INTEGER NOT NULL, " +
                "sms_time INTEGER NOT NULL, result TEXT NOT NULL, reason TEXT, sent_at INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX sent_profile ON sent (profile_id, sent_at)")
    }

    @Test
    fun aVersionTwoFromTheFirstBuildOfSendingIsReadAndItsQueueGoesUnderTheSameIds() = runBlocking<Unit> {
        context.deleteDatabase("t44-v2a.db")
        versionTwoOf53708e6("t44-v2a.db")
        val store = CaptureStore(context, "t44-v2a.db")
        val kept = store.profileStates()["p1"]!!
        assertEquals(4, kept.queue.failures)
        assertEquals(now, kept.lastSmsAt)
        // The wait from the wall clock a day ahead doesn't hold the queue back.
        service(store).runDue()
        assertEquals(listOf(listOf(report(1).clientReportId, report(2).clientReportId)), api.batches)
        assertEquals(setOf(report(1).clientReportId, report(2).clientReportId), store.sent().map { it.clientReportId }.toSet())
        assertEquals(6, store.readableDatabase.version)
        store.close()
        context.deleteDatabase("t44-v2a.db")
    }

    @Test
    fun aVersionTwoWithWaitsOnTheTimeSinceBootKeepsThemAndItsQueue() = runBlocking<Unit> {
        context.deleteDatabase("t44-v2b.db")
        // As this code made it before version 3: the same tables.
        val first = CaptureStore(context, "t44-v2b.db").apply { queue(1, 2) }
        api.reportsAnswer = { ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") }
        service(first).runDue()
        val waiting = first.profileStates()["p1"]!!
        first.writableDatabase.version = 2
        first.close()

        api.reportsAnswer = null
        val again = CaptureStore(context, "t44-v2b.db")
        assertEquals(6, again.readableDatabase.version)
        assertEquals(waiting, again.profileStates()["p1"])
        val s = service(again)
        pass(29)
        s.runDue()
        assertEquals(1, api.batches.size)
        pass(1)
        s.runDue()
        assertEquals(2, api.batches.size)
        assertEquals(api.batches[0], api.batches[1])
        assertEquals(0, again.pendingCount("p1"))
        again.close()
        context.deleteDatabase("t44-v2b.db")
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
            db.execSQL("CREATE TABLE unparsed (id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, sender TEXT NOT NULL, body TEXT NOT NULL, received_at INTEGER NOT NULL, reason TEXT NOT NULL, template_name TEXT, templates_tried TEXT NOT NULL)")
            db.execSQL("CREATE TABLE seen (fingerprint TEXT NOT NULL, received_at INTEGER NOT NULL)")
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
        val s = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid, onRevoked = { told.add(it.id) })
        // Before start(), which sends at once.
        api.reportsAnswer = { ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "") }
        s.start()
        s.runDue()
        for (i in 0 until 100) if (told.isEmpty()) Thread.sleep(20)
        pass(3600)
        s.runDue()
        Thread.sleep(300)
        assertEquals(listOf("p1"), told)
        // The notification itself, under Robolectric: posted on the connection channel.
        RevokeNotifier(context).notify(profiles.profiles.value.single())
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        assertEquals(1, org.robolectric.Shadows.shadowOf(nm).allNotifications.size)
    }

    @Test
    fun aRevokeStoredRightBeforeTheProcessEndedIsToldOnTheNextStartAndOnlyOnce() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val told = Collections.synchronizedList(mutableListOf<String>())
        fun start() = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid, onRevoked = { told.add(it.id) }).start()
        // The 401 was stored; the process ended before anything was told.
        connections.markRevoked("p1")
        start()
        for (i in 0 until 100) if (told.isEmpty()) Thread.sleep(20)
        assertEquals(listOf("p1"), told)
        for (i in 0 until 100) if (store.meta(CaptureStore.KEY_REVOKED_TOLD + "p1") == null) Thread.sleep(20)
        start()
        Thread.sleep(300)
        assertEquals(listOf("p1"), told)
        // Its mark goes with the Profile.
        store.deleteProfileData("p1")
        assertEquals(null, store.meta(CaptureStore.KEY_REVOKED_TOLD + "p1"))
    }

    /** T4.58: nobody was told while notifications weren't allowed, so it isn't over with that. */
    @Test
    fun aRevokeIsToldOnceNotificationsAreAllowed() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(nm)
        val notifier = RevokeNotifier(context)
        fun mark() = store.meta(CaptureStore.KEY_REVOKED_TOLD + "p1")
        fun start() = SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid, onRevoked = notifier::notify).start()
        shadow.setNotificationsEnabled(false)
        connections.markRevoked("p1")
        start()
        Thread.sleep(300)
        assertEquals(null, mark())
        assertEquals(0, nm.activeNotifications.size)

        shadow.setNotificationsEnabled(true)
        start()
        for (i in 0 until 100) if (mark() == null) Thread.sleep(20)
        assertEquals(1, nm.activeNotifications.size)
        nm.cancelAll()
        start()
        Thread.sleep(300)
        assertEquals("once only", 0, nm.activeNotifications.size)

        // This one kind turned off in the phone's settings.
        nm.getNotificationChannel(RevokeNotifier.CHANNEL).importance = android.app.NotificationManager.IMPORTANCE_NONE
        assertEquals(false, notifier.notify(profiles.profiles.value.single()))
    }

    @Test
    fun aProfileRevokedAgainIsToldAgain() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val told = Collections.synchronizedList(mutableListOf<String>())
        connections.markRevoked("p1")
        SendingService(store, profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid, onRevoked = { told.add(it.id) }).start()
        for (i in 0 until 100) if (told.isEmpty()) Thread.sleep(20)
        now = now.plusSeconds(60)
        connections.clearRevoked("p1", "dev1")
        connections.markRevoked("p1")
        for (i in 0 until 100) if (told.size < 2) Thread.sleep(20)
        assertEquals(listOf("p1", "p1"), told)
    }

    /** T4.57: what the notification says is over once the phone is accepted again, or its Profile is gone. */
    @Test
    fun theRevokedNotificationGoesWhenItIsNoLongerTrue() = runBlocking<Unit> {
        profiles.save(profiles.profiles.value.single().copy(id = "p2", name = "two"))
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        fun shown() = nm.activeNotifications.map { it.tag }.toSet()
        fun await(tags: Set<String>) {
            for (i in 0 until 150) if (shown() != tags) Thread.sleep(20)
            assertEquals(tags, shown())
        }
        val other = android.app.Notification.Builder(context, "x").setSmallIcon(io.github.asancart.android.R.drawable.ic_lock).build()
        nm.notify("else", 1, other)
        fun start() {
            val n = RevokeNotifier(context)
            SendingService(CaptureStore(context, null), profiles, connections, jobs, AppLog.forBuild(false), "0.1.0", clock = clock, random = mid, onRevoked = n::notify, onRevokedNow = n::keepOnly).start()
        }
        connections.markRevoked("p1")
        connections.markRevoked("p2")
        start()
        await(setOf("p1", "p2", "else"))
        connections.clearRevoked("p1", "dev1")
        await(setOf("p2", "else"))
        pass(60)
        connections.markRevoked("p1")
        await(setOf("p1", "p2", "else"))
        profiles.remove("p2")
        await(setOf("p1", "else"))
        // Of an earlier process, which ended before it could take it away.
        nm.notify("gone", 30, other)
        start()
        await(setOf("p1", "else"))
    }

    /** T10.40: the job scheduler can be late by more than such a wait. */
    @Test
    fun aShortWaitEndsInTheRunningProcess() = runBlocking<Unit> {
        val store = CaptureStore(context, null).apply { queue(1) }
        val s = service(store)
        api.reportsAnswer = { ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 1) }
        s.runDue()
        assertEquals(1, api.batches.size)
        assertEquals(Duration.ofMillis(3_500), jobs.wakes.last())
        api.reportsAnswer = null
        pass(4)
        for (i in 0 until 300) if (store.pendingCount("p1") > 0) Thread.sleep(20)
        assertEquals("nobody asked for this run", 2, api.batches.size)
        assertEquals(0, store.pendingCount("p1"))
    }

    @Test
    fun aNewHeartbeatIntervalReachesTheTargetAtOnce() = runBlocking<Unit> {
        val s = service(CaptureStore(context, null))
        s.runDue()
        assertEquals(listOf(300), api.beats.map { it.intervalSec })
        profiles.update("p1") { it.copy(heartbeat = HeartbeatSetting(true, 86_400)) }
        s.heartbeatChanged("p1")
        assertEquals(listOf(300, 86_400), api.beats.map { it.intervalSec })
        // Off: the test heartbeat says so (REQ-DEV-022), and no more follow.
        profiles.update("p1") { it.copy(heartbeat = HeartbeatSetting(false, 86_400)) }
        s.test("p1")
        pass(90_000)
        s.runDue()
        assertEquals(listOf(300, 86_400, 0), api.beats.map { it.intervalSec })
    }
}
