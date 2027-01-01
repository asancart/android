package io.github.asancart.android.sending

import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.capture.ProfileSendState
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.Bank
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.CardsResponse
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
import io.github.asancart.android.log.FileLog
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
            this.reports += reports
            return reportsAnswer?.invoke(reports) ?: ApiResult.Ok(reports.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) })
        }

        override suspend fun heartbeat(request: HeartbeatRequest): ApiResult<Unit> {
            beats += request
            return beatAnswer
        }

        /** What each batch had in full. */
        val reports: MutableList<TransferReport> = Collections.synchronizedList(mutableListOf())
        var cardsCalls = 0
        var resendFrom: Instant? = null
        var cardsAnswer: ApiResult<CardsResponse>? = null

        override suspend fun cards(): ApiResult<CardsResponse> {
            cardsCalls++
            return cardsAnswer ?: ApiResult.Ok(CardsResponse(StubDeviceApi.SAMPLE_CARDS, StubDeviceApi.SAMPLE_BANKS, resendFrom))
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
    private val connections = ProfileConnections(profiles, credentials, { _, _ -> api }, "0.1.0", { "p" }, clock = { now }, onCards = { id, shop, from -> sending?.cardsAnswered(id, shop, from) })
    private var sending: SendingService? = null

    private val mid = object : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextDouble() = 0.5
    }

    private fun service(store: CaptureStore, log: AppLog = AppLog.forBuild(false)) =
        SendingService(store, profiles, connections, jobs, log, "0.1.0", clock = clock, random = mid).also { sending = it }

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
        assertEquals("only the Cards", SendingService.CARDS_RETRY, jobs.wakes.last())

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
        assertEquals(SendingService.CARDS_RETRY, jobs.wakes.last())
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
        assertEquals(8, store.readableDatabase.version)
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
        assertEquals(8, again.readableDatabase.version)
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

    // T4.73: the target lost reports it had answered, or the user thinks so

    private val accept: (List<TransferReport>) -> ApiResult<List<ReportResult>> = { b -> ApiResult.Ok(b.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) }) }
    private val full = listOf(
        TransferReport("00000000-0000-4000-8000-000000000101", listOf("ck_melli", "ck_second"), 7_000L, Instant.parse("2026-12-15T07:59:01.123Z"), "ref-77", "melli"),
        TransferReport("00000000-0000-4000-8000-000000000102", listOf("ck_melli"), 7_001L, Instant.parse("2026-12-15T07:59:02Z")),
    )
    private fun ids(vararg i: Int) = i.map { report(it).clientReportId }

    /** One run, and whatever it started. */
    private suspend fun SendingService.run() {
        runDue()
        idle()
    }

    /** Time until the next Cards, which the target answers; then what that started. */
    private suspend fun SendingService.cardsAgain(from: Instant?) {
        api.resendFrom = from
        pass(SendingService.CARDS_EVERY.plus(SendingService.CARDS_SPREAD).seconds)
        val before = api.cardsCalls
        run()
        assertEquals(before + 1, api.cardsCalls)
    }

    @Test
    fun theTargetAsksOnceForWhatItAnsweredAndGetsItAsItWas() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        pass(7_200)
        val lost = now
        pass(60)
        full.forEach { store.enqueue("p1", it, now) }
        store.queue(2, 3)
        api.reportsAnswer = { b -> ApiResult.Ok(b.map { ReportResult(it.clientReportId, when (it.clientReportId) { ids(2).single() -> ReportResult.Outcome.DUPLICATE; ids(3).single() -> ReportResult.Outcome.REJECTED; else -> ReportResult.Outcome.ACCEPTED }, null) }) }
        s.run()
        val activity = store.sent()
        api.reportsAnswer = accept
        api.batches.clear()
        api.reports.clear()

        s.cardsAgain(lost)
        assertEquals("a refused one and one from long before aren't wanted", setOf(full[0], full[1]), api.reports.filter { it.amount < 10_000 }.toSet())
        assertEquals(listOf(full[0].clientReportId, full[1].clientReportId, ids(2).single()), api.batches.single())
        assertEquals("Activity stays as it was", activity, store.sent())
        assertEquals(0, store.pendingCount("p1"))

        s.cardsAgain(lost)
        s.cardsAgain(now.plusSeconds(3 * 86_400))
        s.cardsAgain(null)
        assertEquals("once, and not for a time to come", 1, api.batches.size)
        s.cardsAgain(lost.plusSeconds(1))
        assertEquals("the time to come wasn't kept in mind", 2, api.batches.size)
        // Right after that one the target can't have it all again with yet another time.
        api.resendFrom = lost.plusSeconds(2)
        connections.refreshCards("p1")
        s.run()
        assertEquals(2, api.batches.size)
        s.cardsAgain(lost.plusSeconds(2))
        assertEquals(3, api.batches.size)
    }

    /** The operator set the time of the restoring by mistake, and then the one that the database was restored to. */
    @Test
    fun anEarlierTimeCountsToo() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        val right = now.minusSeconds(60)
        pass(3 * 3600)
        val wrong = now
        api.batches.clear()
        s.cardsAgain(wrong)
        assertEquals("nothing was answered since", emptyList<Any>(), api.batches)
        s.cardsAgain(right)
        assertEquals(listOf(ids(1)), api.batches)
    }

    @Test
    fun eachTimeCountsOnceAlsoWhenItComesBackOrTwoTakeTurns() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        val a = now.minusSeconds(60)
        val b = a.minusSeconds(3600)
        api.batches.clear()
        // Two backends that aren't of one mind, then the time taken out, and the same one set again.
        for (from in listOf(a, b, a, b, a, null, a)) s.cardsAgain(from)
        assertEquals(listOf(ids(1), ids(1)), api.batches)
        // The same moment, written in another way.
        s.cardsAgain(java.time.OffsetDateTime.ofInstant(a, java.time.ZoneOffset.ofHours(3)).toInstant())
        assertEquals(2, api.batches.size)
    }

    @Test
    fun aTimeThatChangesWithEveryAnswerDoesNotGoOnForEver() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        val first = now
        fun hours() = Duration.between(first, now).toHours()
        // Every six hours another time, for two weeks, and a deposit now and then.
        var resends = 0
        var i = 0
        while (hours() < 14 * 24) {
            store.queue(++i)
            s.run()
            api.batches.clear()
            s.cardsAgain(now.minusSeconds(60))
            resends += api.batches.size
        }
        assertTrue("$resends", resends in 2..25)
        assertEquals("no more is remembered", 20.coerceAtMost(resends), store.meta(CaptureStore.KEY_SENT_AGAIN + "p1")!!.lines().size)
        // The time stays as it is from now on: one more at most, when the last ones are long enough ago.
        api.batches.clear()
        val last = now
        repeat(40) { s.cardsAgain(last) }
        assertTrue("${api.batches.size}", api.batches.size <= 1)
    }

    /** What an earlier build of this branch noted, or anything else that is no list of times. */
    @Test
    fun aNoteThatCanNotBeReadIsNoReasonToSendNothing() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        val asked = now.minusSeconds(60)
        api.batches.clear()
        store.setMeta(CaptureStore.KEY_SENT_AGAIN + "p1", "$asked|${now.toEpochMilli()}")
        s.cardsAgain(asked)
        assertEquals(0, api.batches.size)
        store.setMeta(CaptureStore.KEY_SENT_AGAIN + "p1", "nonsense\n|\n$asked|x")
        s.cardsAgain(asked)
        assertEquals(1, api.batches.size)
    }

    @Test
    fun nothingIsKeptForSendingAgainAfterThreeDaysAndNoTimeAsksForMore() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        pass(70 * 3600)
        store.queue(2)
        s.run()
        fun kept() = store.readableDatabase.rawQuery("SELECT client_report_id FROM sent WHERE card_keys IS NOT NULL OR shop_id IS NOT NULL", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        assertEquals(ids(1, 2).toSet(), kept().toSet())
        pass(3 * 3600)
        s.run()
        assertEquals(ids(2), kept())
        assertEquals("Activity keeps both", 2, store.sent().size)
        api.batches.clear()
        s.cardsAgain(Instant.parse("-999999999-01-01T00:00:00Z").plusSeconds(86_400))
        assertEquals(listOf(ids(2)), api.batches)
    }

    @Test
    fun moreThanActivityShowsIsKeptButNotWithoutEnd() {
        val store = CaptureStore(context, null)
        fun send(range: IntRange) = range.chunked(100).forEach { c ->
            val r = c.map(::report)
            pass(1)
            store.inTransaction { r.forEach { store.enqueue("p1", it, now) } }
            store.settle("p1", r.map { it to ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) }, now, "s")
        }
        fun count(where: String) = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM sent WHERE $where", null).use { c -> c.moveToFirst(); c.getInt(0) }
        send(1..600)
        assertEquals(600, count("card_keys IS NOT NULL"))
        send(601..5_300)
        assertEquals(5_000 to 0, count("card_keys IS NOT NULL") to count("card_keys IS NULL"))
        store.pruneSent("p1", now.plus(Duration.ofHours(73)))
        assertEquals(0 to 200, count("card_keys IS NOT NULL") to count("card_keys IS NULL"))
    }

    @Test
    fun anotherShopNeverGetsTheReportsOfTheFirst() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        // Queued to go again, and the phone is paired with another Shop before they are sent.
        assertEquals(1, store.sendAgain("p1", "s", now.minusSeconds(60), null, now))
        store.queue(2)
        profiles.update("p1") { it.copy(connection = it.connection!!.copy(shop = ShopRef("other", "other"))) }
        api.batches.clear()
        s.run()
        assertEquals(listOf(ids(2)), api.batches)
        assertEquals(0, store.pendingCount("p1"))
        api.batches.clear()
        s.cardsAgain(now.minusSeconds(60))
        s.sendAgain().join()
        s.idle()
        assertEquals("its own only", setOf(ids(2)), api.batches.toSet())
    }

    @Test
    fun aFullDiskSendsNoOtherShopsReportsAndDoesNotLoop() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1)
        s.run()
        store.sendAgain("p1", "s", now.minusSeconds(60), null, now)
        profiles.update("p1") { it.copy(connection = it.connection!!.copy(shop = ShopRef("other", "other"))) }
        for (on in listOf("UPDATE", "DELETE")) store.writableDatabase.execSQL("CREATE TRIGGER full_$on BEFORE $on ON outgoing BEGIN SELECT RAISE(ABORT, 'full'); END")
        api.batches.clear()
        s.run()
        assertEquals(emptyList<Any>(), api.batches)
        assertEquals(1, s.queueStatus("p1").failures)
    }

    @Test
    fun newDepositsGoBeforeThoseThatGoAgain() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1, 2)
        s.run()
        pass(600)
        store.sendAgain("p1", "s", now.minusSeconds(3600), null, now)
        store.queue(3)
        assertEquals(ids(3, 1, 2), store.pending("p1").map { it.clientReportId })
        assertEquals(ids(3, 1, 2), store.queued().map { it.second.clientReportId })
        assertEquals("nothing twice", 0, store.sendAgain("p1", "s", now.minusSeconds(3600), null, now))
        assertEquals(3, store.pendingCount("p1"))
    }

    @Test
    fun aProcessThatEndsInBetweenHasQueuedThemOrStillWillAndSendsNoneTwice() = runBlocking<Unit> {
        context.deleteDatabase("t473.db")
        var store = CaptureStore(context, "t473.db")
        store.queue(1, 2)
        service(store).run()
        val asked = now
        pass(4 * 3600)
        for ((table, of) in listOf("outgoing" to "INSERT", "meta" to "INSERT")) {
            store.writableDatabase.execSQL("CREATE TRIGGER crash BEFORE $of ON $table BEGIN SELECT RAISE(ABORT, 'simulated crash'); END")
            service(store).cardsAnswered("p1", "s", asked)
            assertEquals(table, 0 to null, store.pendingCount("p1") to store.meta(CaptureStore.KEY_SENT_AGAIN + "p1"))
            store.writableDatabase.execSQL("DROP TRIGGER crash")
        }
        api.batches.clear()
        assertEquals(2, store.sendAgain("p1", "s", asked.minusSeconds(60), asked, now))
        // Ends here; and once more after the target took them and before the phone heard it.
        store.close()
        store = CaptureStore(context, "t473.db")
        api.reportsAnswer = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        service(store).run()
        store.close()
        store = CaptureStore(context, "t473.db")
        api.reportsAnswer = accept
        pass(3600)
        val s = service(store)
        s.run()
        assertEquals(listOf(ids(1, 2), ids(1, 2)), api.batches)
        s.cardsAnswered("p1", "s", asked)
        s.idle()
        assertEquals(2, api.batches.size)
        assertEquals(0, store.pendingCount("p1"))
        store.close()
        context.deleteDatabase("t473.db")
    }

    @Test
    fun aReportThatIsRefusedNowSaysSoInActivity() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        store.queue(1, 2)
        s.run()
        val before = store.sent().associateBy { it.clientReportId }
        api.reportsAnswer = { b -> ApiResult.Ok(b.map { ReportResult(it.clientReportId, if (it.clientReportId == ids(1).single()) ReportResult.Outcome.REJECTED else ReportResult.Outcome.DUPLICATE, "UNKNOWN_CARD_KEY") }) }
        pass(600)
        s.sendAgain().join()
        s.idle()
        val after = store.sent().associateBy { it.clientReportId }
        assertEquals(before[ids(1).single()]!!.copy(result = ReportResult.Outcome.REJECTED, reason = "UNKNOWN_CARD_KEY"), after[ids(1).single()])
        assertEquals(before[ids(2).single()], after[ids(2).single()])
        api.batches.clear()
        s.sendAgain().join()
        s.idle()
        assertEquals(listOf(ids(2)), api.batches)
    }

    @Test
    fun theUserCanSendAgainWhatIsKeptButNotWhileItRuns() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.run()
        assertEquals(SendAgain.NOTHING, s.again.value)
        store.queue(1)
        s.run()
        assertEquals(SendAgain.POSSIBLE, s.again.value)
        pass(71 * 3600)
        api.reportsAnswer = { ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", 2) }
        s.sendAgain().join()
        s.idle()
        assertEquals(SendAgain.RUNNING, s.again.value)
        api.reportsAnswer = accept
        pass(60)
        s.run()
        assertEquals(SendAgain.POSSIBLE, s.again.value)
        assertEquals(listOf(ids(1), ids(1), ids(1)), api.batches)
        profiles.setEnabled("p1", false)
        s.run()
        assertEquals("the Profile is off", SendAgain.NOTHING, s.again.value)
        s.sendAgain().join()
        assertEquals(0, store.pendingCount("p1"))
    }

    @Test
    fun theCardsAreAskedForEverySixHoursWithoutAHeartbeatAndSoonAfterAnOutage() = runBlocking<Unit> {
        profiles.update("p1") { it.copy(heartbeat = HeartbeatSetting(false, 300)) }
        val store = CaptureStore(context, null)
        val s = service(store)
        s.run()
        assertEquals("the app's start asks by itself", 0, api.cardsCalls)
        pass(SendingService.CARDS_RETRY.seconds)
        api.cardsAnswer = ApiResult.Unreachable("x")
        s.run()
        assertEquals(1, api.cardsCalls)
        assertTrue("${jobs.wakes.last()}", jobs.wakes.last()!! in SendingService.CARDS_RETRY..Duration.ofMinutes(35))
        api.cardsAnswer = null
        pass(35 * 60)
        s.run()
        assertEquals(2, api.cardsCalls)
        // Half of the random part.
        val every = SendingService.CARDS_EVERY + SendingService.CARDS_SPREAD.dividedBy(2)
        assertEquals(every, jobs.wakes.last())
        reboot()
        s.run()
        assertEquals(every, jobs.wakes.last())

        // A deposit finds the target down, and then up again, long after the last Cards.
        pass(2 * 3600)
        store.queue(1)
        api.reportsAnswer = { ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") }
        s.run()
        api.reportsAnswer = accept
        pass(60)
        s.run()
        assertEquals(2, api.cardsCalls)
        val soon = SendingService.BACK_SPREAD.dividedBy(2)
        assertEquals(soon, jobs.wakes.last())
        pass(soon.seconds)
        s.run()
        assertEquals(3, api.cardsCalls)

        // Away once more within the hour: not before it is over.
        pass(60)
        store.queue(2)
        api.reportsAnswer = { ApiResult.Unreachable("x") }
        s.run()
        api.reportsAnswer = accept
        pass(60)
        s.run()
        assertEquals(Duration.ofHours(1) - Duration.ofSeconds(120) + soon, jobs.wakes.last())
        // A 429 is no outage.
        s.cardsAgain(null)
        pass(2 * 3600)
        store.queue(3)
        api.reportsAnswer = { ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", 2) }
        s.run()
        api.reportsAnswer = accept
        pass(60)
        s.run()
        assertTrue(jobs.wakes.last()!! > Duration.ofHours(3))
    }

    @Test
    fun noLogLineHasACardKeyAReferenceOrAnAmount() = runBlocking<Unit> {
        val dir = java.io.File(context.cacheDir, "t473-logs").apply { deleteRecursively() }
        val log = FileLog(dir, env = "test")
        val store = CaptureStore(context, null)
        val s = service(store, log)
        full.forEach { store.enqueue("p1", it, now) }
        s.run()
        pass(4 * 3600)
        s.cardsAnswered("p1", "s", now.minusSeconds(4 * 3600))
        s.idle()
        for (table in listOf("outgoing", "sent")) {
            store.writableDatabase.execSQL("CREATE TRIGGER broken_$table BEFORE ${if (table == "sent") "UPDATE" else "INSERT"} ON $table BEGIN SELECT RAISE(ABORT, 'broken'); END")
        }
        s.sendAgain().join()
        pass(73 * 3600)
        s.run()
        log.errorNow("end", IllegalStateException("x"))
        val text = dir.walk().filter { it.isFile }.joinToString("\n") { it.readText() }
        for (event in listOf("reports_queued_again", "reports_not_queued_again", "sent_not_pruned")) assertTrue("$event in: $text", event in text)
        for (secret in listOf("ck_melli", "ck_second", "ref-77", "7000", "7,000", "7001")) assertFalse(secret, secret in text)
        dir.deleteRecursively()
    }

    /** The tables as version 6 made them, with a report waiting, an SMS in the list and one sent before. */
    @Test
    fun aVersionSixKeepsWhatWaitsWhatIsListedAndWhatWasSent() = runBlocking<Unit> {
        context.deleteDatabase("t473-v6.db")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("t473-v6.db").apply { parentFile?.mkdirs() }, null).use { db ->
            db.execSQL("CREATE TABLE unparsed (id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, sender TEXT NOT NULL, body TEXT NOT NULL, received_at INTEGER NOT NULL, reason TEXT NOT NULL, template_name TEXT, templates_tried TEXT NOT NULL, report_id TEXT)")
            db.execSQL("CREATE TABLE outgoing (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, card_keys TEXT NOT NULL, amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, reference TEXT, created_at INTEGER NOT NULL, bank_id TEXT, tries INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("CREATE TABLE seen (fingerprint TEXT NOT NULL, received_at INTEGER NOT NULL, inbox_id INTEGER, received INTEGER NOT NULL DEFAULT 1)")
            db.execSQL("CREATE INDEX seen_fingerprint ON seen (fingerprint)")
            db.execSQL("CREATE TABLE templates (id TEXT PRIMARY KEY, position INTEGER NOT NULL, bank_id TEXT, version INTEGER NOT NULL, custom INTEGER NOT NULL, body TEXT NOT NULL)")
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("CREATE TABLE sent (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, result TEXT NOT NULL, reason TEXT, sent_at INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX sent_profile ON sent (profile_id, sent_at)")
            db.execSQL("CREATE TABLE profile_state (profile_id TEXT PRIMARY KEY, failures INTEGER NOT NULL DEFAULT 0, retry TEXT, last_error TEXT, stopped TEXT, last_sms_at INTEGER, last_heartbeat_at INTEGER, heartbeat_since TEXT, heartbeat_failures INTEGER NOT NULL DEFAULT 0, heartbeat_retry TEXT, heartbeat_error TEXT)")
            val t = now.toEpochMilli()
            db.execSQL("INSERT INTO outgoing VALUES ('${full[0].clientReportId}', 'p1', 'ck_melli\nck_second', 7000, ${full[0].smsTime.toEpochMilli()}, 'ref-77', $t, 'melli', 2)")
            db.execSQL("INSERT INTO unparsed VALUES ('u1', 'p1', '700717', 'a text', $t, 'NO_TEMPLATE_MATCHED', NULL, '', NULL)")
            db.execSQL("INSERT INTO sent VALUES ('${ids(9).single()}', 'p1', 9000, $t, 'ACCEPTED', NULL, $t)")
            db.execSQL("INSERT INTO seen VALUES ('fp', $t, 5, 1)")
            db.execSQL("INSERT INTO profile_state (profile_id, failures, last_sms_at) VALUES ('p1', 3, $t)")
            db.execSQL("INSERT INTO meta VALUES ('inbox_last_id', '5')")
            db.version = 6
        }
        val store = CaptureStore(context, "t473-v6.db")
        assertEquals(listOf(full[0]), store.pending("p1"))
        assertEquals(listOf("a text"), store.unparsed().map { it.body })
        assertEquals(listOf(9_000L to now), store.sent().map { it.amount to it.sentAt })
        assertEquals(io.github.asancart.android.capture.Arrival.KNOWN, store.arrival("fp", now, 1000, 5))
        assertEquals(3 to now, store.profileStates()["p1"]!!.let { it.queue.failures to it.lastSmsAt })
        assertEquals("5", store.meta(CaptureStore.KEY_INBOX_LAST_ID))
        assertEquals(8, store.readableDatabase.version)
        val s = service(store)
        s.run()
        assertEquals(listOf(full[0]), api.reports)
        api.reports.clear()
        s.sendAgain().join()
        s.idle()
        assertEquals("what was sent before the update lacks what it takes", listOf(full[0]), api.reports)
        assertEquals(2, store.sent().size)
        store.close()
        context.deleteDatabase("t473-v6.db")
    }

    // A deposit that waits is for the Shop it was read for, whomever the Profile is paired with later

    private val first = ShopRef("s", "shop")
    private val second = ShopRef("s2", "another")

    private fun shopStore(name: String? = null) = CaptureStore(context, name, shopOf = { id -> profiles.profiles.value.firstOrNull { it.id == id }?.connection?.shop?.id })

    /** A report as the capture queues it, with its SMS. */
    private fun CaptureStore.capture(i: Int, shop: ShopRef? = first, profile: String = "p1") = inTransaction {
        enqueue(profile, report(i), now, shop)
        insertUnparsed(UnparsedSms("sms-$profile-$i", profile, "700717", "text $i", now, UnparsedReason.REFUSED, "melli-account", emptyList(), report(i).clientReportId, shop))
    }

    /** Paired again, as a new Device. */
    private fun pairedWith(shop: ShopRef, device: String) {
        profiles.update("p1") { it.copy(connection = it.connection!!.copy(deviceId = device, shop = shop, revokedAt = null)) }
        credentials.put("p1", target.baseUrl, device, "dvc_$device")
    }

    private fun CaptureStore.listed() = unparsed().map { Triple(it.id, it.reason, it.shop?.name) }

    @Test
    fun aWaitingDepositGoesToItsOwnShopOnly() = runBlocking<Unit> {
        context.deleteDatabase("wait.db")
        var store = shopStore("wait.db")
        store.capture(1)
        api.reportsAnswer = { ApiResult.Error(503, ErrorCode.HTTP_ERROR, "") }
        service(store).run()
        assertEquals(emptyList<Any>(), store.listed())
        api.batches.clear()
        api.reportsAnswer = accept

        pairedWith(second, "dev2")
        pass(3600)
        service(store).run()
        // And after a restart.
        store.close()
        store = shopStore("wait.db")
        pass(3600)
        var s = service(store)
        s.run()
        assertEquals(emptyList<Any>(), api.batches)
        assertEquals(listOf(Triple("sms-p1-1", UnparsedReason.OTHER_SHOP, "shop")), store.listed())
        assertEquals("it isn't in this Shop's queue", 0 to emptyMap<String, Int>(), store.pendingCount("p1") to store.pendingCounts())
        assertEquals(emptyList<Any>(), s.queued.value)
        assertTrue("nothing wakes the app for it again and again", jobs.wakes.last()!! > SendingService.GUARD)
        assertEquals(mapOf("p1" to listOf("shop" to 1)), store.waitingByShop())
        // The new Shop's own go as always.
        store.capture(2, second)
        s.run()
        assertEquals(listOf(ids(2)), api.batches)
        assertEquals(0, api.beats.last().queueLength)
        assertEquals(1, store.listed().size)

        // Back with the first one, again as a new Device: it goes, once, and its SMS with it.
        api.batches.clear()
        pairedWith(first, "dev3")
        s = service(store)
        s.run()
        s.run()
        assertEquals(listOf(ids(1)), api.batches)
        assertEquals(emptyList<Any>(), store.listed())
        assertEquals(emptyMap<String, Any>(), store.waitingByShop())
        store.close()
        context.deleteDatabase("wait.db")
    }

    @Test
    fun pairedAgainWithTheSameShopNothingChanges() = runBlocking<Unit> {
        val store = shopStore()
        store.capture(1)
        api.reportsAnswer = { ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "") }
        val s = service(store)
        s.run()
        assertEquals(1, store.pendingCount("p1"))
        api.batches.clear()
        api.reportsAnswer = accept
        // The Shop may have got another name meanwhile.
        pairedWith(first.copy(name = "renamed"), "dev2")
        assertEquals(emptyList<Any>(), store.listed())
        s.run()
        assertEquals(listOf(ids(1)), api.batches)
        assertEquals(0, store.pendingCount("p1"))
    }

    @Test
    fun aFullDiskSendsAWaitingDepositToNoOtherShopEither() = runBlocking<Unit> {
        val store = shopStore()
        store.capture(1)
        for (on in listOf("UPDATE", "DELETE")) store.writableDatabase.execSQL("CREATE TRIGGER full_$on BEFORE $on ON outgoing BEGIN SELECT RAISE(ABORT, 'full'); END")
        pairedWith(second, "dev2")
        // The last guard by itself, as if the Profile changed between the query and the call.
        assertEquals(emptyList<Any>(), store.trying(listOf(report(1)), second.id))
        assertEquals(listOf(report(1)), store.trying(listOf(report(1)), first.id))
        val s = service(store)
        s.run()
        assertEquals(emptyList<Any>(), api.batches)
        pairedWith(first, "dev3")
        s.run()
        assertEquals(listOf(ids(1)), api.batches)
    }

    @Test
    fun anotherProfileOfTheFirstShopIsNotTouchedAndTakesNothingOver() = runBlocking<Unit> {
        val store = shopStore()
        profiles.save(profiles.profiles.value.single().copy(id = "p2", name = "p2"))
        credentials.put("p2", target.baseUrl, "dev1", "dvc_two")
        store.capture(1)
        store.capture(2, profile = "p2")
        pairedWith(second, "dev2")
        service(store).run()
        assertEquals(listOf(ids(2)), api.batches)
        assertEquals(listOf("sms-p1-1"), store.unparsed().map { it.id })
    }

    /** Version 7 didn't note the Shop: what waits counts as for the one the Profile has at the update. */
    @Test
    fun whatWaitedBeforeTheUpdateIsForTheShopOfThen() = runBlocking<Unit> {
        context.deleteDatabase("wait-v7.db")
        val old = CaptureStore(context, "wait-v7.db")
        old.capture(1, shop = null)
        old.writableDatabase.execSQL("CREATE TABLE o7 AS SELECT client_report_id, profile_id, card_keys, amount, sms_time, reference, created_at, bank_id, tries, again_shop FROM outgoing")
        old.writableDatabase.execSQL("DROP TABLE outgoing")
        old.writableDatabase.execSQL(
            "CREATE TABLE outgoing (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, card_keys TEXT NOT NULL, amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, " +
                "reference TEXT, created_at INTEGER NOT NULL, bank_id TEXT, tries INTEGER NOT NULL DEFAULT 0, again_shop TEXT)",
        )
        old.writableDatabase.execSQL("INSERT INTO outgoing SELECT * FROM o7")
        old.writableDatabase.execSQL("DROP TABLE o7")
        old.insertUnparsed(UnparsedSms("unread", "p1", "700717", "text", now.minusSeconds(5), UnparsedReason.NO_TEMPLATE_MATCHED, null, emptyList()))
        old.writableDatabase.execSQL("CREATE TABLE u7 AS SELECT id, profile_id, sender, body, received_at, reason, template_name, templates_tried, report_id FROM unparsed")
        old.writableDatabase.execSQL("DROP TABLE unparsed")
        old.writableDatabase.execSQL("ALTER TABLE u7 RENAME TO unparsed")
        old.writableDatabase.version = 7
        old.close()

        val store = shopStore("wait-v7.db")
        api.reportsAnswer = { ApiResult.Unreachable("x") }
        service(store).run()
        assertEquals(8, store.readableDatabase.version)
        assertEquals(mapOf("p1" to listOf("shop" to 1)), store.waitingByShop())
        api.batches.clear()
        api.reportsAnswer = accept
        pairedWith(second, "dev2")
        pass(3600)
        service(store).run()
        assertEquals(emptyList<Any>(), api.batches)
        assertEquals(listOf(Triple("sms-p1-1", UnparsedReason.OTHER_SHOP, "shop"), Triple("unread", UnparsedReason.OTHER_SHOP, "shop")), store.listed())
        store.close()
        context.deleteDatabase("wait-v7.db")
    }
}
