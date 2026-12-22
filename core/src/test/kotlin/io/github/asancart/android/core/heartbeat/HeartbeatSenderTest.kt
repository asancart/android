package io.github.asancart.android.core.heartbeat

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.HeartbeatRequest
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.SendAccess
import io.github.asancart.android.core.queue.SendError
import kotlinx.coroutines.test.runTest
import io.github.asancart.android.core.time.Moment
import java.time.Instant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T4.4: heartbeats (REQ-DEV-003, REQ-DEV-022, REQ-APP-004, REQ-APP-028, REQ-APP-030). */
class HeartbeatSenderTest {
    private val now = Instant.parse("2026-12-15T08:00:00Z")
    private val lastSms = Instant.parse("2026-12-15T07:55:00Z")

    private fun profile(enabled: Boolean = true, heartbeat: HeartbeatSetting = HeartbeatSetting(true, 300), revoked: Boolean = false, paired: Boolean = true) = Profile(
        id = "p",
        name = "p",
        target = ApiTarget.platform("http://10.0.2.2:8080"),
        connection = if (paired) Connection("dev1", "phone", ShopRef("s", "shop"), emptyList(), emptyList(), revokedAt = if (revoked) now else null) else null,
        heartbeat = heartbeat,
        enabled = enabled,
    )

    private class Target(var answer: ApiResult<Unit> = ApiResult.Ok(Unit)) {
        val requests = mutableListOf<HeartbeatRequest>()
        val api: DeviceApi = object : DeviceApi by StubDeviceApi() {
            override suspend fun heartbeat(request: HeartbeatRequest): ApiResult<Unit> {
                requests += request
                return answer
            }
        }
    }

    private val revokedCalls = mutableListOf<String>()
    private val accepted = mutableListOf<String>()
    private var t = 0L

    private fun sender(access: SendAccess) = HeartbeatSender(
        access = { access },
        appVersion = "0.1.0",
        queueLength = { 7 },
        lastSmsAt = { lastSms },
        onUnauthorized = { id, d -> revokedCalls += "$id/$d" },
        onAccepted = { id, d, was -> accepted += "$id/$d/$was" },
        clock = { now },
        nanoTime = { t.also { t += 42_000_000 } },
    )

    @Test
    fun `a periodic heartbeat sends its interval, the queue length and the last SMS time`() = runTest {
        val target = Target()
        val b = sender(SendAccess.Ready(target.api, "dev1", revoked = false)).send(profile(), test = false)
        assertEquals(Beat.Sent(now, 42), b)
        assertEquals(listOf(HeartbeatRequest(300, "0.1.0", 7, lastSms)), target.requests)
        assertEquals(listOf("p/dev1/false"), accepted)
    }

    @Test
    fun `interval_sec is 0 while periodic heartbeats don't run (REQ-DEV-022)`() = runTest {
        for (p in listOf(profile(heartbeat = HeartbeatSetting(false, 600)), profile(enabled = false))) {
            val target = Target()
            sender(SendAccess.Ready(target.api, "dev1", revoked = false)).send(p, test = true)
            assertEquals(0, target.requests.single().intervalSec)
        }
    }

    @Test
    fun `a 401 marks the pairing revoked`() = runTest {
        val target = Target(ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "این دستگاه"))
        val b = sender(SendAccess.Ready(target.api, "dev1", revoked = false)).send(profile(), test = true)
        assertEquals(Beat.Revoked(SendError.Answer(401, ErrorCode.UNAUTHORIZED, "این دستگاه")), b)
        assertEquals(listOf("p/dev1"), revokedCalls)
    }

    @Test
    fun `errors come back exact, with latency only on success`() = runTest {
        val target = Target(ApiResult.Error(429, ErrorCode.RATE_LIMITED, "تعداد", retryAfterSec = 3))
        assertEquals(Beat.Failed(SendError.Answer(429, ErrorCode.RATE_LIMITED, "تعداد", 3)), sender(SendAccess.Ready(target.api, "dev1", false)).send(profile(), test = true))
        target.answer = ApiResult.Unreachable("SocketTimeoutException")
        assertEquals(Beat.Failed(SendError.Unreachable("SocketTimeoutException")), sender(SendAccess.Ready(target.api, "dev1", false)).send(profile(), test = true))
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun `a revoked Profile sends no periodic heartbeat, its test is try again and clears the state on success`() = runTest {
        val target = Target()
        assertEquals(Beat.NotSent(Beat.Why.REVOKED), sender(SendAccess.Ready(target.api, "dev1", revoked = true)).send(profile(revoked = true), test = false))
        assertTrue(target.requests.isEmpty())
        assertEquals(Beat.Sent(now, 42, wasRevoked = true), sender(SendAccess.Ready(target.api, "dev1", revoked = true)).send(profile(revoked = true), test = true))
        assertEquals(listOf("p/dev1/true"), accepted)
        // While revoked, periodic heartbeats don't run, so the test says monitoring off.
        assertEquals(0, target.requests.single().intervalSec)
    }

    @Test
    fun `no call without a usable credential, a store out of service is a failure to retry`() = runTest {
        assertEquals(Beat.NotSent(Beat.Why.CREDENTIAL_LOST), sender(SendAccess.CredentialLost).send(profile(), test = true))
        assertEquals(Beat.NotSent(Beat.Why.REVOKED), sender(SendAccess.Revoked).send(profile(), test = true))
        assertEquals(Beat.NotSent(Beat.Why.NOT_PAIRED), sender(SendAccess.NotPaired).send(profile(paired = false), test = true))
        assertEquals(Beat.Failed(SendError.Unreachable("credential_store_unavailable")), sender(SendAccess.StoreUnavailable).send(profile(), test = true))
        val target = Target(ApiResult.NoCredential)
        assertEquals(Beat.NotSent(Beat.Why.CREDENTIAL_LOST), sender(SendAccess.Ready(target.api, "dev1", false)).send(profile(), test = true))
        assertTrue(revokedCalls.isEmpty())
    }

    private val mid = object : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextDouble() = 0.5
    }

    private fun at(sec: Long) = Moment(now.plusSeconds(sec), 1_000_000 + sec * 1000, 1)

    private fun left(p: Profile, s: HeartbeatStatus, sec: Long) = HeartbeatSender.untilDue(p, s, at(sec))?.seconds

    @Test
    fun `due at once the first time, then every interval`() {
        val p = profile()
        assertEquals(0L, left(p, HeartbeatStatus(), 0))
        val sent = HeartbeatStatus().after(Beat.Sent(now, 42), test = false, intervalSec = 300, now = at(0))
        assertEquals(now, sent.lastSentAt)
        assertEquals(300L, left(p, sent, 0))
        assertEquals(1L, left(p, sent, 299))
        assertEquals(0L, left(p, sent, 4000))
        // The interval is the Profile's now, not the one when it was sent.
        assertEquals(40L, left(profile(heartbeat = HeartbeatSetting(true, 60)), sent, 20))
        assertNull(left(profile(enabled = false), sent, 0))
        assertNull(left(profile(heartbeat = HeartbeatSetting(false, 300)), sent, 0))
        assertNull(left(profile(revoked = true), sent, 0))
        assertNull(left(profile(paired = false), sent, 0))
    }

    @Test
    fun `failures back off like the queue, jittered, never later than the interval`() {
        fun waits(intervalSec: Int, error: SendError, random: Random): List<Long> {
            var s = HeartbeatStatus()
            return (1..8).map {
                s = s.after(Beat.Failed(error), test = false, intervalSec = intervalSec, now = at(0), random = random)
                s.retry!!.length.seconds
            }
        }
        val high = object : Random() {
            override fun nextBits(bitCount: Int) = 0
            override fun nextDouble() = 1.0
        }
        val down = SendError.Answer(503, ErrorCode.HTTP_ERROR, "")
        assertEquals(listOf(30L, 60, 120, 240, 250, 250, 250, 250), waits(300, down, mid))
        assertEquals(listOf(36L, 72, 144, 288, 300, 300, 300, 300), waits(300, down, high).map { it + if (it == 299L) 1 else 0 })
        assertEquals(listOf(30L, 50, 50, 50, 50, 50, 50, 50), waits(60, down, mid))
        assertEquals(listOf(30L, 60, 120, 240, 480, 960, 1800, 1800), waits(86_400, down, mid))
        assertEquals(listOf(30L, 60, 120, 240, 300, 300, 300, 300), waits(86_400, SendError.Unreachable("x"), mid))
        // A longer Retry-After goes past the interval, up to the cap of five minutes.
        assertEquals(90L, waits(60, SendError.Answer(429, ErrorCode.RATE_LIMITED, "", 90), mid).first())
        assertEquals(300L, waits(60, SendError.Answer(429, ErrorCode.RATE_LIMITED, "", 3600), mid).first())
        assertEquals(300L, waits(300, SendError.Answer(429, ErrorCode.RATE_LIMITED, "", Long.MAX_VALUE), mid).first())
    }

    @Test
    fun `success starts over, a revoke leaves no retry, a failed test leaves the backoff but obeys Retry-After`() {
        val down = Beat.Failed(SendError.Answer(503, ErrorCode.HTTP_ERROR, ""))
        val sent = HeartbeatStatus().after(Beat.Sent(now, 1), test = false, intervalSec = 300, now = at(0))
        val failed = sent.after(down, test = false, intervalSec = 300, now = at(300), random = mid)
        assertEquals(1, failed.failures)
        assertEquals(now, failed.lastSentAt)
        assertEquals(30L, left(profile(), failed, 300))

        val tested = failed.after(down, test = true, intervalSec = 300, now = at(310), random = mid)
        assertEquals(1, tested.failures)
        assertEquals(20L, left(profile(), tested, 310))
        val limited = failed.after(Beat.Failed(SendError.Answer(429, ErrorCode.RATE_LIMITED, "", 90)), test = true, intervalSec = 300, now = at(310), random = mid)
        assertEquals(90L, left(profile(), limited, 310))
        assertEquals(failed, failed.after(Beat.NotSent(Beat.Why.GONE), test = true, intervalSec = 300, now = at(310)))
        // A periodic one that couldn't be sent isn't tried again at once either.
        assertEquals(2, failed.after(Beat.NotSent(Beat.Why.CREDENTIAL_LOST), test = false, intervalSec = 300, now = at(330), random = mid).failures)

        assertNull(failed.after(Beat.Revoked(SendError.Answer(401, ErrorCode.UNAUTHORIZED, "")), test = false, intervalSec = 300, now = at(330)).retry)
        assertEquals(HeartbeatStatus(lastSentAt = now, since = at(330)), failed.after(Beat.Sent(now, 1), test = true, intervalSec = 300, now = at(330)))
    }
}
