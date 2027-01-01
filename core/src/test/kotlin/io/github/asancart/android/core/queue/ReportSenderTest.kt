package io.github.asancart.android.core.queue

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.SendAccess
import kotlinx.coroutines.test.runTest
import io.github.asancart.android.core.time.Moment
import io.github.asancart.android.core.time.Wait
import java.time.Duration
import java.time.Instant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T4.4: the queue's send rules (REQ-APP-013, REQ-DEV-002, REQ-DEV-010, REQ-DEV-011, REQ-APP-030). */
class ReportSenderTest {
    private val now = Instant.parse("2026-12-15T08:00:00Z")

    private class MemoryQueue : QueueStore {
        val items = mutableMapOf<String, MutableList<TransferReport>>()
        val sent = mutableListOf<Pair<TransferReport, ReportResult>>()

        override fun pending(profileId: String, limit: Int) = items[profileId].orEmpty().take(limit)

        override fun pendingCount(profileId: String) = items[profileId].orEmpty().size

        val tries = mutableMapOf<String, Int>()

        override fun trying(batch: List<TransferReport>, shopId: String?) = batch.filter { r -> items.values.any { r in it } }.onEach { tries.merge(it.clientReportId, 1, Int::plus) }

        override fun notTaken(batch: List<TransferReport>) = batch.forEach { tries.merge(it.clientReportId, -1, Int::plus) }

        override fun settle(profileId: String, results: List<Pair<TransferReport, ReportResult>>, at: Instant, shopId: String?) {
            for (r in results) if (items[profileId]?.remove(r.first) == true) sent += r
        }
    }

    private fun report(i: Int) = TransferReport("00000000-0000-4000-8000-%012d".format(i), listOf("ck_a"), 1_000L + i, Instant.parse("2026-12-15T07:00:00Z"))

    /** A target that answers [answers] in turn and records each batch it got. */
    private class Target(vararg answers: (List<TransferReport>) -> ApiResult<List<ReportResult>>) {
        val batches = mutableListOf<List<String>>()
        private val queue = ArrayDeque(answers.toList())
        val api: DeviceApi = object : DeviceApi by StubDeviceApi() {
            override suspend fun submitReports(reports: List<TransferReport>): ApiResult<List<ReportResult>> {
                batches += reports.map { it.clientReportId }
                return queue.removeFirst()(reports)
            }
        }
    }

    private val accept: (List<TransferReport>) -> ApiResult<List<ReportResult>> = { b -> ApiResult.Ok(b.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED) }) }

    private fun sender(q: QueueStore, access: SendAccess, revoked: MutableList<String> = mutableListOf()) =
        ReportSender(q, { access }, { id, device -> revoked += "$id/$device" }, clock = { now })

    @Test
    fun `a queue goes in batches of 100, oldest first, and every result leaves it`() = runTest {
        val q = MemoryQueue().apply { items["p"] = (1..250).map(::report).toMutableList() }
        val t = Target(accept, { b -> ApiResult.Ok(b.mapIndexed { i, r -> ReportResult(r.clientReportId, if (i == 0) ReportResult.Outcome.DUPLICATE else ReportResult.Outcome.ACCEPTED) }) }, { b ->
            ApiResult.Ok(b.map { ReportResult(it.clientReportId, ReportResult.Outcome.REJECTED, "UNKNOWN_CARD_KEY") })
        })
        val f = sender(q, SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p")
        assertEquals(Flush.Done(250), f)
        assertEquals(listOf(100, 100, 50), t.batches.map { it.size })
        assertEquals(report(1).clientReportId, t.batches[0][0])
        assertEquals(report(101).clientReportId, t.batches[1][0])
        assertEquals(0, q.pendingCount("p"))
        assertEquals(50, q.sent.count { it.second.result == ReportResult.Outcome.REJECTED })
        assertEquals(1, q.sent.count { it.second.result == ReportResult.Outcome.DUPLICATE })
    }

    @Test
    fun `on a network error, 5xx, 422 or 429 everything stays and the resend keeps its keys`() = runTest {
        for (fail in listOf<ApiResult<List<ReportResult>>>(
            ApiResult.Unreachable("ConnectException"),
            ApiResult.Error(503, ErrorCode.HTTP_ERROR, ""),
            ApiResult.Error(422, ErrorCode.VALIDATION_FAILED, "برخی اطلاعات"),
            ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 40),
            ApiResult.Error(200, ErrorCode.INVALID_RESPONSE, ""),
        )) {
            val q = MemoryQueue().apply { items["p"] = (1..3).map(::report).toMutableList() }
            val t = Target({ fail }, accept)
            val s = sender(q, SendAccess.Ready(t.api, "dev1", revoked = false))
            assertIs<Flush.Retry>(s.flush("p"), fail.toString())
            assertEquals(3, q.pendingCount("p"))
            assertEquals(Flush.Done(3), s.flush("p"))
            // REQ-DEV-010: the same client_report_ids again, so the target answers the original results.
            assertEquals(t.batches[0], t.batches[1])
        }
    }

    @Test
    fun `a 401 marks the pairing revoked and stops - no retry, the queue stays`() = runTest {
        val q = MemoryQueue().apply { items["p"] = (1..3).map(::report).toMutableList() }
        val t = Target({ ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "این دستگاه دیگر...") })
        val revoked = mutableListOf<String>()
        val f = sender(q, SendAccess.Ready(t.api, "dev1", revoked = false), revoked).flush("p")
        assertEquals(Flush.Stopped(Flush.Stop.REVOKED, 0), f)
        assertEquals(listOf("p/dev1"), revoked)
        assertEquals(3, q.pendingCount("p"))
        assertEquals(QueueStatus(stopped = Flush.Stop.REVOKED), QueueStatus().after(f, Moment(now, 0, 1)))
    }

    @Test
    fun `a 401 after a first batch went keeps the rest`() = runTest {
        val q = MemoryQueue().apply { items["p"] = (1..150).map(::report).toMutableList() }
        val t = Target(accept, { ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "") })
        assertEquals(Flush.Stopped(Flush.Stop.REVOKED, 100), sender(q, SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p"))
        assertEquals(50, q.pendingCount("p"))
    }

    @Test
    fun `no call for a revoked Profile, a lost credential or one not paired, a store out of service is retried`() = runTest {
        val t = Target()
        for ((access, want) in listOf(
            SendAccess.Ready(t.api, "dev1", revoked = true) to Flush.Stopped(Flush.Stop.REVOKED, 0),
            SendAccess.Revoked to Flush.Stopped(Flush.Stop.REVOKED, 0),
            SendAccess.CredentialLost to Flush.Stopped(Flush.Stop.CREDENTIAL_LOST, 0),
            SendAccess.NotPaired to Flush.Stopped(Flush.Stop.NOT_PAIRED, 0),
            SendAccess.Gone to Flush.Stopped(Flush.Stop.GONE, 0),
            SendAccess.StoreUnavailable to Flush.Retry(SendError.Unreachable(ReportSender.STORE_UNAVAILABLE), 0),
        )) {
            val q = MemoryQueue().apply { items["p"] = mutableListOf(report(1)) }
            assertEquals(want, sender(q, access).flush("p"), access.toString())
            assertEquals(1, q.pendingCount("p"))
        }
        assertTrue(t.batches.isEmpty())
    }

    @Test
    fun `NoCredential from the adapter is a lost credential, not a 401`() = runTest {
        val q = MemoryQueue().apply { items["p"] = mutableListOf(report(1)) }
        val revoked = mutableListOf<String>()
        val t = Target({ ApiResult.NoCredential })
        assertEquals(Flush.Stopped(Flush.Stop.CREDENTIAL_LOST, 0), sender(q, SendAccess.Ready(t.api, "dev1", revoked = false), revoked).flush("p"))
        assertTrue(revoked.isEmpty())
    }

    @Test
    fun `results for other keys are an invalid answer and settle nothing`() = runTest {
        val q = MemoryQueue().apply { items["p"] = mutableListOf(report(1), report(2)) }
        val t = Target({ b -> ApiResult.Ok(listOf(ReportResult(b[0].clientReportId, ReportResult.Outcome.ACCEPTED), ReportResult("other", ReportResult.Outcome.ACCEPTED))) })
        assertEquals(Flush.Retry(SendError.Answer(200, ErrorCode.INVALID_RESPONSE, ""), 0), sender(q, SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p"))
        assertEquals(2, q.pendingCount("p"))
    }

    @Test
    fun `a report taken back right before the call isn't sent, and only a refusal unmarks a try`() = runTest {
        val queue = MemoryQueue().apply { items["p"] = mutableListOf(report(1)) }
        val q = object : QueueStore by queue {
            var left = 2
            override fun pending(profileId: String, limit: Int) = if (left-- > 0) listOf(report(1), report(2)) else emptyList()
        }
        val t = Target(accept, accept)
        sender(q, SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p")
        assertEquals(listOf(listOf(report(1).clientReportId)), t.batches)

        for ((status, tries) in listOf(401 to 0, 422 to 0, 429 to 1, 408 to 1, 500 to 1, 502 to 1, 503 to 1, 0 to 1)) {
            val m = MemoryQueue().apply { items["p"] = mutableListOf(report(1)) }
            val answer: ApiResult<List<ReportResult>> = if (status == 0) ApiResult.Unreachable("timeout") else ApiResult.Error(status, "X", "")
            sender(m, SendAccess.Ready(Target({ answer }).api, "dev1", revoked = false)).flush("p")
            assertEquals(tries, m.tries[report(1).clientReportId], "$status")
        }
    }

    @Test
    fun `a store that keeps a settled item doesn't loop`() = runTest {
        val stuck = object : QueueStore {
            override fun pending(profileId: String, limit: Int) = listOf(report(1))
            override fun pendingCount(profileId: String) = 1
            override fun trying(batch: List<TransferReport>, shopId: String?) = batch
            override fun notTaken(batch: List<TransferReport>) = Unit
            override fun settle(profileId: String, results: List<Pair<TransferReport, ReportResult>>, at: Instant, shopId: String?) = Unit
        }
        val t = Target(accept, accept)
        assertEquals(Flush.Retry(SendError.Answer(0, ReportSender.QUEUE_NOT_SETTLED, ""), 1), sender(stuck, SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p"))
        assertEquals(1, t.batches.size)
    }

    @Test
    fun `reports that may not go and can't be taken off don't loop, and the Shop is told to the store (T4_73)`() = runTest {
        val shops = mutableListOf<String?>()
        val q = MemoryQueue().apply { items["p"] = mutableListOf(report(1)) }
        val refusing = object : QueueStore by q {
            override fun trying(batch: List<TransferReport>, shopId: String?) = emptyList<TransferReport>().also { shops += shopId }
        }
        val t = Target(accept)
        assertEquals(Flush.Retry(SendError.Answer(0, ReportSender.QUEUE_NOT_SETTLED, ""), 0), sender(refusing, SendAccess.Ready(t.api, "dev1", revoked = false, shopId = "s")).flush("p"))
        assertEquals(listOf<String?>("s", "s"), shops)
        assertTrue(t.batches.isEmpty())
    }

    @Test
    fun `an empty queue makes no call`() = runTest {
        val t = Target()
        assertEquals(Flush.Done(0), sender(MemoryQueue(), SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p"))
        assertTrue(t.batches.isEmpty())
    }

    @Test
    fun `backoff doubles from 30 s to 30 min, unreachable to 5 min, jitter 20 percent, Retry-After wins when longer`() {
        val mid = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = 0.5
        }
        val answer = SendError.Answer(503, ErrorCode.HTTP_ERROR, "")
        assertEquals(listOf(30L, 60, 120, 240, 480, 960, 1800, 1800), (1..8).map { Backoff.delay(it, answer, mid).seconds })
        assertEquals(listOf(30L, 60, 120, 240, 300, 300), (1..6).map { Backoff.delay(it, SendError.Unreachable("x"), mid).seconds })
        assertEquals(Duration.ofSeconds(1800), Backoff.delay(60, answer, mid))
        val low = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = 0.0
        }
        assertEquals(24L, Backoff.delay(1, answer, low).seconds)
        assertEquals(40L, Backoff.delay(1, SendError.Answer(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 40), low).seconds)
    }

    @Test
    fun `a busy target is tried again after its short Retry-After, spread out, then with the backoff (T10_40)`() {
        fun at(share: Double) = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = share
        }
        val busy = SendError.Answer(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 2)
        fun waits(share: Double, e: SendError = busy) = (1..6).map { Backoff.delay(it, e, at(share)).toMillis() }
        assertEquals(listOf(2_000L, 2_000, 2_000, 24_000, 48_000, 96_000), waits(0.0))
        assertEquals(listOf(4_500L, 7_000, 12_000, 30_000, 60_000, 120_000), waits(0.5))
        assertTrue(waits(0.999)[0] < 7_000, "within a few seconds")
        // None of these is a busy moment: as before.
        for (e in listOf(busy.copy(retryAfterSec = null), busy.copy(httpStatus = 503, retryAfterSec = 2), SendError.Answer(503, "", ""))) {
            assertEquals(listOf(30_000L, 60_000, 120_000), waits(0.5, e).take(3), e.toString())
        }
        assertEquals(30_000L, waits(0.5, SendError.Unreachable("x"))[0])
        assertEquals(40_000L, waits(0.5, busy.copy(retryAfterSec = 40))[0], "a longer one is no short wait")
        assertTrue(waits(0.0, busy.copy(retryAfterSec = 30)).all { it >= 24_000 })
    }

    @Test
    fun `200 phones refused in the same moment don't come back in the same second (T10_40)`() {
        val busy = SendError.Answer(429, ErrorCode.RATE_LIMITED, "", retryAfterSec = 2)
        val random = Random(1)
        for ((n, seconds) in listOf(1 to 5, 2 to 10, 3 to 20)) {
            val back = List(200) { Backoff.delay(n, busy, random).seconds }.groupingBy { it }.eachCount()
            assertEquals(seconds, back.size, "try $n: spread over $seconds seconds")
            assertTrue(back.values.max() <= 3 * 200 / seconds, "try $n: $back")
        }
    }

    @Test
    fun `queue status counts failures, starts over after progress or success, and keeps nothing when done`() {
        val mid = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = 0.5
        }
        val e = SendError.Unreachable("x")
        val at = Moment(now, 5_000, 1)
        val s1 = QueueStatus().after(Flush.Retry(e, 0), at, mid)
        assertEquals(QueueStatus(1, Wait(at, Duration.ofSeconds(30)), e), s1)
        val s2 = s1.after(Flush.Retry(e, 0), at, mid)
        assertEquals(2, s2.failures)
        assertEquals(Wait(at, Duration.ofSeconds(60)), s2.retry)
        assertEquals(1, s2.after(Flush.Retry(e, sent = 100), at, mid).failures)
        assertEquals(QueueStatus(), s2.after(Flush.Done(3), at))
        assertNull(s2.after(Flush.Stopped(Flush.Stop.CREDENTIAL_LOST, 0), at).retry)
    }

    @Test
    fun `a Retry-After is capped at five minutes, a negative one is none`() {
        val low = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = 0.0
        }
        fun wait(retryAfter: Long?) = Backoff.delay(1, SendError.Answer(429, ErrorCode.RATE_LIMITED, "", retryAfter), low)
        assertEquals(Duration.ofSeconds(299), wait(299))
        for (huge in listOf(300L, 301, 3600, 86_400L * 30, 1_000_000_000, 9_200_000_000_000_000, 100_000_000_000_000_000, Long.MAX_VALUE)) {
            assertEquals(Duration.ofMinutes(5), wait(huge), "Retry-After $huge")
        }
        for (none in listOf(null, 0L, -1, Long.MIN_VALUE)) assertEquals(Duration.ofSeconds(24), wait(none), "Retry-After $none")
    }

    @Test
    fun `a phone that can't write the results down keeps the batch, to send again under the same ids`() = runTest {
        val full = object : QueueStore {
            override fun pending(profileId: String, limit: Int) = listOf(report(1))
            override fun pendingCount(profileId: String) = 1
            override fun trying(batch: List<TransferReport>, shopId: String?): List<TransferReport> = throw IllegalStateException("disk full")
            override fun notTaken(batch: List<TransferReport>) = Unit
            override fun settle(profileId: String, results: List<Pair<TransferReport, ReportResult>>, at: Instant, shopId: String?): Unit = throw IllegalStateException("disk full")
        }
        val t = Target(accept, accept)
        assertEquals(Flush.Retry(SendError.Answer(0, ReportSender.QUEUE_NOT_SETTLED, ""), 0), sender(full, SendAccess.Ready(t.api, "dev1", revoked = false)).flush("p"))
        assertEquals(1, t.batches.size)
    }

    @Test
    fun `a heartbeat that gets through ends the wait, not a Retry-After that still runs, and keeps the count`() {
        val at = Moment(now, 5_000, 1)
        val later = Moment(now.plusSeconds(100), 105_000, 1)
        val down = QueueStatus(6, Wait(at, Duration.ofMinutes(30)), SendError.Answer(503, ErrorCode.HTTP_ERROR, ""))
        assertEquals(down.copy(retry = null), down.targetReached(later))
        val limited = QueueStatus(1, Wait(at, Duration.ofSeconds(300)), SendError.Answer(429, ErrorCode.RATE_LIMITED, "", 300))
        assertEquals(limited, limited.targetReached(later))
        // The Retry-After is over, the backoff isn't: the heartbeat ends it.
        val shortAsk = QueueStatus(3, Wait(at, Duration.ofSeconds(120)), SendError.Answer(429, ErrorCode.RATE_LIMITED, "", 60))
        assertNull(shortAsk.targetReached(later).retry)
        assertEquals(QueueStatus(), QueueStatus().targetReached(later))
    }
}
