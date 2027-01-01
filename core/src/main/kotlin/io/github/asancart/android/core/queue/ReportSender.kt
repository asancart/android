package io.github.asancart.android.core.queue

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.profile.EventSink
import io.github.asancart.android.core.profile.SendAccess
import io.github.asancart.android.core.time.Moment
import io.github.asancart.android.core.time.Wait
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * The outgoing queue on disk, one per Profile (one Profile is one API target, REQ-APP-020). The app
 * keeps it in SQLite; tests in memory.
 */
interface QueueStore {
    /** The oldest [limit] Transfer Reports of [profileId], oldest first. */
    fun pending(profileId: String, limit: Int): List<TransferReport>

    fun pendingCount(profileId: String): Int

    /**
     * Right before [batch] goes out: returns those of it still in the queue, the only ones to send, and
     * marks them as tried. From here on a report may have reached the target. [shopId]: whom they go to. A
     * report that is sent again goes to the Shop that had it before only (T4.73); one for another Shop is dropped.
     */
    fun trying(batch: List<TransferReport>, shopId: String? = null): List<TransferReport>

    /** The target answered the last try of [batch] without taking it: that try's mark goes. */
    fun notTaken(batch: List<TransferReport>)

    /**
     * REQ-DEV-011: every item with a result leaves the queue, in one transaction, and is recorded as
     * sent with its result (REJECTED ones show in Activity, REQ-APP-030). Items already gone are skipped.
     * [shopId]: the Shop that answered; only it may get them again.
     */
    fun settle(profileId: String, results: List<Pair<TransferReport, ReportResult>>, at: Instant, shopId: String? = null)
}

/**
 * Sends a Profile's queue (REQ-APP-013, REQ-DEV-002, REQ-DEV-011): batches of at most
 * [BATCH] in queue order, each with `device_time` set by the adapter per attempt. An item leaves the
 * queue only with a result (ACCEPTED, DUPLICATE or REJECTED); on any other answer everything stays
 * and the caller retries later ([Flush.Retry]). A resend keeps its `client_report_id`, so the target
 * answers its original result (REQ-DEV-010) and nothing is reported twice.
 *
 * A `401` marks the Profile revoked for the pairing that sent it ([onUnauthorized]) and stops
 * sending: no retry loop (REQ-APP-030). A Profile revoked or with its credential lost sends nothing
 * (REQ-APP-030a); a credential store out of service is retried as an unreachable target (T4.34).
 *
 * Logs carry the Profile id, counts, results and error codes only: never amounts, Card Keys or the
 * credential (REQ-OPS-011).
 */
class ReportSender(
    private val store: QueueStore,
    private val access: (profileId: String) -> SendAccess,
    private val onUnauthorized: (profileId: String, deviceId: String) -> Unit,
    private val events: EventSink = EventSink { _, _ -> },
    private val clock: () -> Instant = Instant::now,
) {
    suspend fun flush(profileId: String): Flush {
        var sent = 0
        val settledIds = HashSet<String>()
        var skipped = emptyList<TransferReport>()
        while (true) {
            val next = store.pending(profileId, BATCH)
            // A store that kept a settled item would make this loop forever; stop and try later instead.
            if (next.any { it.clientReportId in settledIds }) return retry(profileId, SendError.Answer(0, QUEUE_NOT_SETTLED, ""), sent)
            if (next.isEmpty()) {
                if (sent > 0) events.event("queue_flushed", "profile_id" to profileId, "sent" to sent)
                return Flush.Done(sent)
            }
            val a = when (val x = access(profileId)) {
                is SendAccess.Ready -> if (x.revoked) return stopped(profileId, Flush.Stop.REVOKED, sent) else x
                SendAccess.Revoked -> return stopped(profileId, Flush.Stop.REVOKED, sent)
                SendAccess.CredentialLost -> return stopped(profileId, Flush.Stop.CREDENTIAL_LOST, sent)
                SendAccess.NotPaired -> return stopped(profileId, Flush.Stop.NOT_PAIRED, sent)
                SendAccess.Gone -> return stopped(profileId, Flush.Stop.GONE, sent)
                SendAccess.StoreUnavailable -> return retry(profileId, SendError.Unreachable(STORE_UNAVAILABLE), sent)
            }
            // A phone that can't write the mark down still sends: a deposit must not wait for free space.
            val batch = attempt { store.trying(next, a.shopId) } ?: next
            if (batch.isEmpty()) {
                // The user took them back meanwhile; the same ones again can't be taken off the disk.
                if (next == skipped) return retry(profileId, SendError.Answer(0, QUEUE_NOT_SETTLED, ""), sent)
                skipped = next
                continue
            }
            when (val r = a.api.submitReports(batch)) {
                is ApiResult.Ok -> {
                    val byId = r.value.associateBy { it.clientReportId }
                    val settled = batch.mapNotNull { item -> byId[item.clientReportId]?.let { item to it } }
                    if (settled.size != batch.size) {
                        // The adapter checks the count; results for other keys are an invalid answer.
                        return retry(profileId, SendError.Answer(200, ErrorCode.INVALID_RESPONSE, ""), sent)
                    }
                    try {
                        store.settle(profileId, settled, clock(), a.shopId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The phone couldn't write it down (disk full): the whole batch stays and goes
                        // again later under the same ids, which the target answers as before (REQ-DEV-010).
                        return retry(profileId, SendError.Answer(0, QUEUE_NOT_SETTLED, ""), sent)
                    }
                    settled.forEach { settledIds += it.first.clientReportId }
                    sent += settled.size
                    val counts = settled.groupingBy { it.second.result }.eachCount()
                    events.event(
                        "reports_sent",
                        "profile_id" to profileId,
                        "accepted" to (counts[ReportResult.Outcome.ACCEPTED] ?: 0),
                        "duplicate" to (counts[ReportResult.Outcome.DUPLICATE] ?: 0),
                        "rejected" to (counts[ReportResult.Outcome.REJECTED] ?: 0),
                    )
                    for ((_, res) in settled) {
                        if (res.result == ReportResult.Outcome.REJECTED) events.event("report_rejected", "profile_id" to profileId, "reason" to res.reason)
                    }
                }
                is ApiResult.Error -> {
                    if (r.httpStatus in NOT_TAKEN) attempt { store.notTaken(batch) }
                    if (r.unauthorized) {
                        onUnauthorized(profileId, a.deviceId)
                        return stopped(profileId, Flush.Stop.REVOKED, sent)
                    }
                    return retry(profileId, SendError.Answer(r.httpStatus, r.code, r.message, r.retryAfterSec), sent)
                }
                is ApiResult.Unreachable -> return retry(profileId, SendError.Unreachable(r.reason), sent)
                ApiResult.NoCredential -> return stopped(profileId, Flush.Stop.CREDENTIAL_LOST, sent)
            }
        }
    }

    private fun <T> attempt(write: () -> T): T? = try {
        write()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun stopped(profileId: String, why: Flush.Stop, sent: Int): Flush {
        events.event("queue_stopped", "profile_id" to profileId, "reason" to why.name.lowercase(), "sent" to sent, "pending" to store.pendingCount(profileId))
        return Flush.Stopped(why, sent)
    }

    private fun retry(profileId: String, error: SendError, sent: Int): Flush {
        events.event("queue_send_failed", "profile_id" to profileId, *error.logFields(), "sent" to sent, "pending" to store.pendingCount(profileId))
        return Flush.Retry(error, sent)
    }

    companion object {
        /**
         * Answers that refuse the whole request, so nothing of it was taken. Not a 429: a target that cuts a
         * long batch answers it after it stored the first items (REQ-DEV-036). Nor a 408 or 5xx, which a proxy
         * can send while the target goes on.
         */
        private val NOT_TAKEN = setOf(400, 401, 403, 404, 413, 415, 422)

        /** REQ-DEV-002: 1..100 items a request. */
        const val BATCH = 100

        /** [SendError.Unreachable.reason] when the credential store can't be read (T4.34). */
        const val STORE_UNAVAILABLE = "credential_store_unavailable"

        /** Not a contract code: the phone couldn't take a sent item off its queue. */
        const val QUEUE_NOT_SETTLED = "QUEUE_NOT_SETTLED"
    }
}

/** The outcome of one [ReportSender.flush]. */
sealed interface Flush {
    /** Every item reached the target: the queue is empty. */
    data class Done(val sent: Int) : Flush

    /** Something stays: send again later, after [QueueStatus.retry]. */
    data class Retry(val error: SendError, val sent: Int) : Flush

    /** Nothing is sent until the user acts (pairs again) or the Profile changes; no retry loop. */
    data class Stopped(val why: Stop, val sent: Int) : Flush

    enum class Stop { REVOKED, CREDENTIAL_LOST, NOT_PAIRED, GONE }
}

/** Why a send or heartbeat didn't get through: what the app shows (REQ-APP-014, REQ-APP-028). */
sealed interface SendError {
    /** The target answered an error ([httpStatus] 0: found on the phone before a request). */
    data class Answer(val httpStatus: Int, val code: String, val message: String, val retryAfterSec: Long? = null) : SendError

    /** No answer: no network, the target down, a timeout, or the credential store out of service. */
    data class Unreachable(val reason: String) : SendError

    /** The target was down or out of reach, not just unwilling. */
    val outage: Boolean get() = this is Unreachable || this is Answer && httpStatus >= 500

    fun logFields(): Array<Pair<String, Any?>> = when (this) {
        is Answer -> arrayOf("http" to httpStatus, "code" to code)
        is Unreachable -> arrayOf("reason" to reason)
    }
}

/**
 * A queue's retry state (REQ-APP-013, REQ-APP-014): how many sends in a row failed, the wait before
 * the next one (null: none), the last error, and whether sending stopped until the user acts.
 */
data class QueueStatus(
    val failures: Int = 0,
    val retry: Wait? = null,
    val lastError: SendError? = null,
    val stopped: Flush.Stop? = null,
) {
    /**
     * A heartbeat got through at [now]: the target is back, so the wait ends, unless it is a
     * `Retry-After` the target asked for that still runs. The count stays, so a queue that keeps
     * failing goes on backing off.
     */
    fun targetReached(now: Moment): QueueStatus {
        val w = retry ?: return this
        return if (Backoff.retryAfter(lastError) > w.from.passed(now)) this else copy(retry = null)
    }

    /** The status after [flush] ended at [now]. */
    fun after(flush: Flush, now: Moment, random: Random = Random.Default): QueueStatus = when (flush) {
        is Flush.Done -> QueueStatus()
        is Flush.Stopped -> QueueStatus(stopped = flush.why, lastError = lastError)
        is Flush.Retry -> {
            // Something got through: the target is up again, so the backoff starts over.
            val n = if (flush.sent > 0) 1 else failures + 1
            QueueStatus(n, Wait(now, Backoff.delay(n, flush.error, random)), flush.error)
        }
    }
}

/**
 * REQ-DEV-011 backoff (my call): 30 s after the first failure, doubling up to 30 minutes, ±20 % so
 * many phones don't retry in step. A `Retry-After` that is longer is waited out, up to
 * [MAX_RETRY_AFTER]: a wrong one must not park a queue. An unreachable target waits at most 5
 * minutes: the app also sends at once when the network returns (REQ-APP-013).
 *
 * A `429` with a short `Retry-After` is a busy moment, not an outage (REQ-DEV-036, T10.40): the first
 * [QUICK_TRIES] waits are that long plus a random part, which doubles, so phones refused together
 * don't come back together. If it goes on, the backoff starts from its beginning.
 */
object Backoff {
    val FIRST: Duration = Duration.ofSeconds(30)
    val MAX: Duration = Duration.ofMinutes(30)
    val MAX_UNREACHABLE: Duration = Duration.ofMinutes(5)
    /** Within a heartbeat interval and well inside a Session's 15 minutes (my call, T4.4 review). */
    val MAX_RETRY_AFTER: Duration = Duration.ofMinutes(5)

    const val QUICK_TRIES = 3

    /** The random part of the first quick wait is at most this long. */
    val QUICK_SPREAD: Duration = Duration.ofSeconds(5)

    private const val JITTER = 0.2

    /** The wait after the [failures]th failure in a row; [longest] caps the backoff, not a `Retry-After`. */
    fun delay(failures: Int, error: SendError?, random: Random = Random.Default, longest: Duration = MAX): Duration {
        val cap = minOf(longest, if (error is SendError.Unreachable) MAX_UNREACHABLE else MAX)
        val asked = retryAfter(error)
        val busy = error is SendError.Answer && error.httpStatus == 429 && !asked.isZero && asked <= FIRST
        if (busy && failures <= QUICK_TRIES) {
            val spread = QUICK_SPREAD.multipliedBy(1L shl (failures - 1).coerceAtLeast(0))
            return asked.plusMillis((spread.toMillis() * random.nextDouble()).toLong())
        }
        val n = if (busy) failures - QUICK_TRIES else failures
        val base = minOf(FIRST.multipliedBy(1L shl (n - 1).coerceIn(0, 16)), cap)
        val jittered = Duration.ofMillis((base.toMillis() * (1 - JITTER + 2 * JITTER * random.nextDouble())).toLong())
        return maxOf(jittered, asked)
    }

    /** [error]'s `Retry-After`, at most [MAX_RETRY_AFTER]; zero when it has none, or a negative one. */
    fun retryAfter(error: SendError?): Duration =
        Duration.ofSeconds(((error as? SendError.Answer)?.retryAfterSec ?: 0).coerceIn(0, MAX_RETRY_AFTER.seconds))

    /** The backoff base whose longest jittered wait is [d]. */
    fun withinJitter(d: Duration): Duration = Duration.ofMillis((d.toMillis() / (1 + JITTER)).toLong())
}
