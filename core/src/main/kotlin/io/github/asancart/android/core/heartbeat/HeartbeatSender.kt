package io.github.asancart.android.core.heartbeat

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.HeartbeatRequest
import io.github.asancart.android.core.profile.EventSink
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.SendAccess
import io.github.asancart.android.core.queue.Backoff
import io.github.asancart.android.core.queue.ReportSender
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.time.Moment
import io.github.asancart.android.core.time.Wait
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/**
 * Heartbeats (REQ-DEV-003, REQ-APP-004, REQ-APP-028). A periodic one goes every `interval_sec` while
 * the Profile is on, paired, not revoked and its heartbeat is on; the test button sends one at once,
 * whatever the switch. `interval_sec` is the Profile's interval while periodic heartbeats run and `0`
 * otherwise, so a test from a Profile without them restates "monitoring off" (REQ-DEV-022).
 *
 * A `401` marks the Profile revoked for the pairing that sent it and stops periodic heartbeats
 * (REQ-APP-030). A test on a revoked Profile is «دوباره امتحان کن»: when it succeeds the target takes
 * the credential again, the revoked state goes ([onAccepted]) and the queue flushes.
 */
class HeartbeatSender(
    private val access: (profileId: String) -> SendAccess,
    private val appVersion: String,
    private val queueLength: (profileId: String) -> Int,
    private val lastSmsAt: (profileId: String) -> Instant?,
    private val onUnauthorized: (profileId: String, deviceId: String) -> Unit,
    /** A heartbeat got through with the pairing deviceId; [Beat.Sent.wasRevoked] when it was revoked. */
    private val onAccepted: (profileId: String, deviceId: String, wasRevoked: Boolean) -> Unit = { _, _, _ -> },
    private val events: EventSink = EventSink { _, _ -> },
    private val clock: () -> Instant = Instant::now,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** One heartbeat for [profile]; [test] for the test button (REQ-APP-028) and «دوباره امتحان کن». */
    suspend fun send(profile: Profile, test: Boolean): Beat {
        val a = when (val x = access(profile.id)) {
            is SendAccess.Ready -> if (x.revoked && !test) return Beat.NotSent(Beat.Why.REVOKED) else x
            SendAccess.Revoked -> return Beat.NotSent(Beat.Why.REVOKED)
            SendAccess.CredentialLost -> return Beat.NotSent(Beat.Why.CREDENTIAL_LOST)
            SendAccess.NotPaired -> return Beat.NotSent(Beat.Why.NOT_PAIRED)
            SendAccess.Gone -> return Beat.NotSent(Beat.Why.GONE)
            SendAccess.StoreUnavailable -> return failed(profile.id, test, SendError.Unreachable(ReportSender.STORE_UNAVAILABLE))
        }
        val request = HeartbeatRequest(
            intervalSec = wireInterval(profile),
            appVersion = appVersion,
            queueLength = queueLength(profile.id),
            lastSmsAt = lastSmsAt(profile.id),
        )
        val started = nanoTime()
        val r = a.api.heartbeat(request)
        val latencyMs = (nanoTime() - started) / 1_000_000
        return when (r) {
            is ApiResult.Ok -> {
                onAccepted(profile.id, a.deviceId, a.revoked)
                events.event("heartbeat_sent", "profile_id" to profile.id, "test" to test, "interval_sec" to request.intervalSec, "queue_length" to request.queueLength, "ms" to latencyMs)
                Beat.Sent(clock(), latencyMs, a.revoked)
            }
            is ApiResult.Error -> {
                if (r.unauthorized) {
                    onUnauthorized(profile.id, a.deviceId)
                    events.event("heartbeat_failed", "profile_id" to profile.id, "test" to test, "http" to 401, "code" to r.code)
                    Beat.Revoked(SendError.Answer(r.httpStatus, r.code, r.message))
                } else {
                    failed(profile.id, test, SendError.Answer(r.httpStatus, r.code, r.message, r.retryAfterSec))
                }
            }
            is ApiResult.Unreachable -> failed(profile.id, test, SendError.Unreachable(r.reason))
            ApiResult.NoCredential -> Beat.NotSent(Beat.Why.CREDENTIAL_LOST)
        }
    }

    private fun failed(profileId: String, test: Boolean, e: SendError): Beat {
        events.event("heartbeat_failed", "profile_id" to profileId, "test" to test, *e.logFields())
        return Beat.Failed(e)
    }

    companion object {
        /** `interval_sec` (REQ-DEV-003): the interval while periodic heartbeats run, else `0` (REQ-DEV-022). */
        fun wireInterval(profile: Profile): Int = if (periodic(profile)) profile.heartbeat.intervalSec else 0

        /** Periodic heartbeats run for a Profile that is on, paired, not revoked, with its heartbeat on. */
        fun periodic(profile: Profile): Boolean = profile.enabled && profile.paired && !profile.revoked && profile.heartbeat.enabled

        /**
         * How long until [profile]'s next periodic heartbeat, given its [status]; null when it has
         * none. A Profile that never sent one is due at once (zero).
         */
        fun untilDue(profile: Profile, status: HeartbeatStatus, now: Moment): Duration? {
            if (!periodic(profile)) return null
            val interval = status.since?.let { Wait(it, Duration.ofSeconds(profile.heartbeat.intervalSec.toLong())).remaining(now) } ?: Duration.ZERO
            return maxOf(interval, status.retry?.remaining(now) ?: Duration.ZERO)
        }
    }
}

/** The outcome of one heartbeat. */
sealed interface Beat {
    /** `204` at [at], after [latencyMs]; [wasRevoked]: «دوباره امتحان کن» cleared the revoked state. */
    data class Sent(val at: Instant, val latencyMs: Long, val wasRevoked: Boolean = false) : Beat

    /** The target answered an error or couldn't be reached: the exact error for the app (REQ-APP-028). */
    data class Failed(val error: SendError) : Beat

    /** `401`: the Profile is revoked now (REQ-APP-030). */
    data class Revoked(val error: SendError) : Beat

    /** Nothing sent: no call can be made for the Profile now. */
    data class NotSent(val why: Why) : Beat

    enum class Why { REVOKED, CREDENTIAL_LOST, NOT_PAIRED, GONE }
}

/**
 * A Profile's heartbeat state: the last one that got through (for the app, [lastSentAt]; for timing,
 * [since]), and how the ones after it failed.
 */
data class HeartbeatStatus(
    val lastSentAt: Instant? = null,
    val since: Moment? = null,
    val failures: Int = 0,
    val retry: Wait? = null,
    val error: SendError? = null,
) {
    /**
     * The status after [beat] at [now]. A failed periodic heartbeat is retried with the queue's
     * [Backoff], but never later than its [intervalSec] (jitter included), so a target that comes back
     * hears from the Device within one interval, well inside the three of REQ-DEV-020; only a longer
     * `Retry-After` goes past it. A failed [test] is the user's own call: it leaves the backoff as it
     * was, apart from its `Retry-After`.
     */
    fun after(beat: Beat, test: Boolean, intervalSec: Int, now: Moment, random: Random = Random.Default): HeartbeatStatus {
        val failed = when (beat) {
            is Beat.Sent -> return HeartbeatStatus(lastSentAt = beat.at, since = now)
            // No retry loop until the Profile is connected again (REQ-APP-030).
            is Beat.Revoked -> return copy(failures = 0, retry = null, error = beat.error)
            is Beat.Failed -> beat.error
            is Beat.NotSent -> if (test) return this else null
        }
        if (test) {
            val asked = Backoff.retryAfter(failed)
            return copy(error = failed, retry = if (asked > (retry?.remaining(now) ?: Duration.ZERO)) Wait(now, asked) else retry)
        }
        val n = failures + 1
        val longest = Backoff.withinJitter(Duration.ofSeconds(intervalSec.toLong()))
        return copy(failures = n, retry = Wait(now, Backoff.delay(n, failed, random, longest)), error = failed ?: error)
    }
}
