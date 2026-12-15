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
import java.time.Instant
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

    @Test
    fun `next due time - at once the first time, then every interval, a minute after a failure`() {
        val p = profile()
        assertEquals(Instant.EPOCH, HeartbeatSender.nextDue(p, null, null))
        assertEquals(now.plusSeconds(300), HeartbeatSender.nextDue(p, now, null))
        assertEquals(now.plusSeconds(300), HeartbeatSender.nextDue(p, now, now.minusSeconds(10)))
        // Failed after the last success: a minute later, unless the interval comes later still.
        assertEquals(now.plusSeconds(300), HeartbeatSender.nextDue(p, now, now.plusSeconds(10)))
        assertEquals(now.plusSeconds(4000 + 60), HeartbeatSender.nextDue(p, now, now.plusSeconds(4000)))
        assertEquals(now.plusSeconds(60), HeartbeatSender.nextDue(p, null, now))
        // An interval under a minute can't be set (60..86400), so a minute is the shortest retry.
        assertEquals(now.plusSeconds(60 + 60), HeartbeatSender.nextDue(profile(heartbeat = HeartbeatSetting(true, 60)), null, now.plusSeconds(60)))
        assertNull(HeartbeatSender.nextDue(profile(enabled = false), now, null))
        assertNull(HeartbeatSender.nextDue(profile(heartbeat = HeartbeatSetting(false, 300)), now, null))
        assertNull(HeartbeatSender.nextDue(profile(revoked = true), now, null))
        assertNull(HeartbeatSender.nextDue(profile(paired = false), now, null))
    }
}
