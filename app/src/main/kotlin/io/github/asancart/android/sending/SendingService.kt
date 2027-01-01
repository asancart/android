package io.github.asancart.android.sending

import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.capture.ProfileSendState
import io.github.asancart.android.capture.SentReport
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.heartbeat.HeartbeatSender
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.profile.ProfileRepository
import io.github.asancart.android.core.profile.SendAccess
import io.github.asancart.android.core.queue.Backoff
import io.github.asancart.android.core.queue.Flush
import io.github.asancart.android.core.queue.QueueStatus
import io.github.asancart.android.core.queue.ReportSender
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.core.time.DeviceClock
import io.github.asancart.android.core.time.Moment
import io.github.asancart.android.core.time.Wait
import io.github.asancart.android.log.AppLog
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * Sending on the phone (T4.4): each Profile's outgoing queue (REQ-APP-013, REQ-DEV-011) and its
 * periodic heartbeat (REQ-APP-004, REQ-DEV-003), plus the test heartbeat (REQ-APP-028).
 *
 * [runDue] sends every queue whose retry wait is over and every heartbeat that is due, then asks
 * [jobs] to wake the app when the next one is, once a network is up. That job is persisted, so it
 * survives a reboot, and it waits for a network, so nothing is tried in airplane mode; when the
 * network returns the job runs and the queue flushes. A queued report also sends at once ([kick]).
 * The queue itself is on disk ([CaptureStore]); an item leaves it only with a result, and a resend
 * keeps its `client_report_id`, so a report reaches the target once (REQ-DEV-010).
 *
 * The process can end at any moment, so the wake-up is set first: before a report is written to the
 * queue ([queueing]) and before a run's first call. A queued report always has one. Waits are
 * measured with the time since boot ([DeviceClock]), so a change of the phone's clock moves none.
 *
 * One run at a time ([mutex]); the test heartbeat doesn't wait for it.
 */
class SendingService(
    private val store: CaptureStore,
    private val profiles: ProfileRepository,
    private val connections: ProfileConnections,
    private val jobs: SendJobs,
    private val log: AppLog,
    appVersion: String,
    /** Pending counts changed: the capture's queue sizes are published again. */
    private val onQueueChanged: () -> Unit = {},
    /** A Profile became revoked, by any call's `401` (REQ-APP-030: one notification). False: the user couldn't be told. */
    private val onRevoked: (Profile) -> Boolean = { true },
    /** The Profiles that are revoked now changed: what was said of any other is over (T4.57). */
    private val onRevokedNow: (ids: Set<String>) -> Unit = {},
    private val clock: DeviceClock,
    private val random: Random = Random.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> log.error("sending_failed", e) })
    private val mutex = Mutex()
    private val sendStates = SendStates(store, log)

    /** The revoked times this process has dealt with, by Profile id; used by one collector only. */
    private val told = HashMap<String, String>()

    /** Runs in a row that failed as a whole (the database can't be read). */
    private var failedRuns = 0

    /** Held while the next wake-up is worked out and set, and while a report is queued ([queueing]). */
    private val wakeLock = Any()

    /** The end of a wait shorter than [GUARD], in this process. */
    private var soon: Job? = null

    private val statesFlow = MutableStateFlow<Map<String, ProfileSendState>>(emptyMap())
    private val sentFlow = MutableStateFlow<List<SentReport>>(emptyList())
    private val queuedFlow = MutableStateFlow<List<Pair<String, TransferReport>>>(emptyList())
    private val againFlow = MutableStateFlow(SendAgain.NOTHING)

    /** Per Profile id: retry state and last error, last SMS, last heartbeat (REQ-APP-014, REQ-APP-029). */
    val states: StateFlow<Map<String, ProfileSendState>> = statesFlow.asStateFlow()

    /** Reports the targets answered, newest first (Activity). */
    val sent: StateFlow<List<SentReport>> = sentFlow.asStateFlow()

    /** Reports waiting, oldest first, with their Profile id (Activity). */
    val queued: StateFlow<List<Pair<String, TransferReport>>> = queuedFlow.asStateFlow()

    /** Whether the user can have the last reports sent again (T4.73). */
    val again: StateFlow<SendAgain> = againFlow.asStateFlow()

    private val reports = ReportSender(
        store = store,
        access = connections::sendAccess,
        onUnauthorized = { id, device -> connections.markRevokedFor(id, device) },
        events = { name, fields -> log.info(name, *fields) },
        clock = { clock.now().wall },
    )

    private val heartbeats = HeartbeatSender(
        access = connections::sendAccess,
        appVersion = appVersion,
        queueLength = store::pendingCount,
        lastSmsAt = { id -> sendStates.get(id).lastSmsAt },
        onUnauthorized = { id, device -> connections.markRevokedFor(id, device) },
        onAccepted = { id, device, wasRevoked -> if (wasRevoked) connections.clearRevoked(id, device) },
        events = { name, fields -> log.info(name, *fields) },
        clock = { clock.now().wall },
    )

    /** App start: show the state, run what is due, and run again whenever a Profile changes. */
    fun start() {
        scope.launch { publish() }
        kick()
        scope.launch {
            var before: Set<String>? = null
            profiles.profiles.collect { list ->
                for (p in list) tellRevoked(p)
                val revoked = list.filter { it.revoked }.map { it.id }.toSet()
                if (revoked != before) onRevokedNow(revoked)
                before = revoked
            }
        }
        scope.launch {
            // Switch, pairing, revoked state or heartbeat setting changed: queues and heartbeats follow.
            profiles.profiles.map { list -> list.map { Triple(it.id, it.connection, Pair(it.enabled, it.heartbeat)) } }
                .distinctUntilChanged().drop(1).collect { kick() }
        }
    }

    /**
     * REQ-APP-030: one notification each time [p] is revoked. What was told is on disk, written after it:
     * a process that ends right after the 401 tells it on the next start (T4.49), and one that ends in
     * between replaces the notification with the same one. While notifications aren't allowed nothing is told:
     * the next change of a Profile or the next start tries again.
     */
    private fun tellRevoked(p: Profile) {
        val at = p.connection?.revokedAt?.toString() ?: return
        val key = CaptureStore.KEY_REVOKED_TOLD + p.id
        if (told[p.id] == at) return
        try {
            if (store.meta(key) != at) {
                if (!onRevoked(p)) return
                store.setMeta(key, at)
            }
        } catch (e: RuntimeException) {
            log.error("revoked_told_not_stored", e, "profile_id" to p.id)
        }
        told[p.id] = at
    }

    /** Run now: a report was queued, a Profile changed, or the network came back. */
    fun kick(): Job = scope.launch { runDue() }

    /** A wake-up within [GUARD], whatever is set now. */
    fun guard() = queueing {}

    /**
     * Runs [write], which queues reports, with a wake-up set before it: if the process ends right after
     * the write, the job still sends them. No run can drop that wake-up in between, as [schedule] waits.
     */
    fun queueing(write: () -> Unit) = synchronized(wakeLock) {
        wake { jobs.ensure(GUARD) }
        write()
    }

    /**
     * REQ-APP-013 "flush when the network returns": queues and heartbeats that failed for want of a
     * network are tried at once, not after their backoff.
     */
    fun onNetworkAvailable(): Job = scope.launch {
        for ((id, s) in sendStates.all()) {
            val queue = s.queue.lastError is SendError.Unreachable && s.queue.retry != null
            val heartbeat = s.heartbeat.error is SendError.Unreachable && s.heartbeat.retry != null
            if (!queue && !heartbeat) continue
            sendStates.update(id) {
                it.copy(
                    queue = if (queue) it.queue.copy(retry = null) else it.queue,
                    heartbeat = if (heartbeat) it.heartbeat.copy(retry = null) else it.heartbeat,
                )
            }
        }
        runDue()
    }

    /**
     * REQ-APP-028 «ارسال سیگنال آزمایشی», and «دوباره امتحان کن» on a revoked Profile (REQ-APP-030):
     * one heartbeat at once. Never a Transfer Report. On success after a revoke, the queue flushes.
     */
    suspend fun test(profileId: String): Beat {
        val profile = profiles.profiles.value.firstOrNull { it.id == profileId } ?: return Beat.NotSent(Beat.Why.GONE)
        val beat = heartbeats.send(profile, test = true)
        record(profile, beat, test = true, queueTried = false)
        publish()
        if (beat is Beat.Sent) kick()
        return beat
    }

    /**
     * REQ-APP-004: the heartbeat's interval changed. The target hears it at once: it would go on waiting
     * by the old one, and report a silent Device after three of those (REQ-DEV-020).
     */
    suspend fun heartbeatChanged(profileId: String) {
        sendStates.update(profileId) { it.copy(heartbeat = it.heartbeat.copy(since = null, retry = null)) }
        runDue()
    }

    /**
     * REQ-DEV-008: the target answered Cards, asked for by whichever part of the app. [resendFrom]: it lost reports it
     * had answered since then. They are queued again once for each time ([CaptureStore.sendAgain]), whoever runs the
     * target; a time that isn't over yet is none. Never throws: the Cards are good whatever becomes of this.
     */
    fun cardsAnswered(profileId: String, shopId: String, resendFrom: Instant?) {
        val now = clock.now()
        sendStates.update(profileId) { it.copy(cards = Wait(now, CARDS_EVERY + spread(CARDS_SPREAD))) }
        if (resendFrom == null || resendFrom > now.wall + CLOCK_MARGIN) return
        val from = maxOf(resendFrom - CLOCK_MARGIN, now.wall - CaptureStore.AGAIN_KEEP)
        if ((queueAgain(profileId, shopId, from, resendFrom, now.wall) ?: 0) == 0) return
        scope.launch {
            onQueueChanged()
            runDue()
        }
    }

    /** The user has every report sent again that is kept for it, of each Profile that is on and can send (T4.73). */
    fun sendAgain(): Job = scope.launch {
        val now = clock.now().wall
        for ((id, shop) in againable()) queueAgain(id, shop, now - CaptureStore.AGAIN_KEEP, null, now)
        publish()
        onQueueChanged()
        runDue()
    }

    private fun queueAgain(profileId: String, shopId: String, from: Instant, asked: Instant?, now: Instant): Int? = try {
        var n: Int? = null
        queueing { n = store.sendAgain(profileId, shopId, from, asked, now) }
        n?.also { log.info("reports_queued_again", "profile_id" to profileId, "count" to it, "by" to if (asked == null) "user" else "target") }
    } catch (e: RuntimeException) {
        // A full disk. The target asks again with the next Cards.
        log.error("reports_not_queued_again", e, "profile_id" to profileId)
        null
    }

    /** Profile and Shop of each pairing that works and is on. */
    private fun againable(): List<Pair<String, String>> =
        profiles.profiles.value.filter { it.enabled && it.paired && !it.revoked }.map { it.id to it.connection!!.shop.id }

    private fun spread(most: Duration): Duration = Duration.ofMillis((most.toMillis() * random.nextDouble()).toLong())

    /**
     * After a call that got through: when the target was down before it, its Cards are asked for soon and not in hours,
     * as it may have lost reports (T4.73). Not within [CARDS_PAUSE] of the last answer, and not by all phones at once.
     */
    private fun targetBack(profileId: String, before: ProfileSendState) {
        if (before.queue.lastError?.outage != true && before.heartbeat.error?.outage != true) return
        val now = clock.now()
        sendStates.update(profileId) {
            val w = it.cards ?: return@update it
            val passed = w.from.passed(now)
            val left = (CARDS_PAUSE - passed).coerceAtLeast(Duration.ZERO) + spread(BACK_SPREAD)
            if (w.remaining(now) <= left) it else it.copy(cards = Wait(w.from, passed + left))
        }
    }

    /** Asks for the Cards when it is time: new ones, and whether the target wants reports again ([cardsAnswered]). */
    private suspend fun cards(p: Profile) {
        val now = clock.now()
        val w = sendStates.get(p.id).cards
        if (w?.over(now) == true) connections.refreshCards(p.id)
        // No answer, or none noted yet: the app's start asks by itself.
        if (w == null || w.over(now)) sendStates.update(p.id) {
            if (it.cards != w) it else it.copy(cards = if (w == null) Wait(now, CARDS_RETRY) else Wait(w.from, w.from.passed(now) + CARDS_RETRY + spread(BACK_SPREAD)))
        }
    }

    suspend fun runDue() = mutex.withLock {
        try {
            schedule()
            val list = profiles.profiles.value
            sendStates.keepOnly(list.map { it.id }.toSet())
            for (p in list) {
                try {
                    p.connection?.let {
                        store.noteShop(p.id, it.shop)
                        store.dropAgain(p.id, it.shop.id)
                    }
                    store.pruneSent(p.id, clock.now().wall)
                } catch (e: RuntimeException) {
                    // A full disk. Sending doesn't wait for that.
                    log.error("sent_not_pruned", e, "profile_id" to p.id)
                }
                try {
                    runProfile(p)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Its state can't be read. That never stops the others.
                    log.error("profile_run_failed", e, "profile_id" to p.id)
                }
            }
            publish()
            schedule()
            failedRuns = 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The database can't be read at all: try the whole run again later.
            log.error("send_run_failed", e)
            failedRuns++
            synchronized(wakeLock) { wake { jobs.set(Backoff.delay(failedRuns, null, random)) } }
        }
    }

    private suspend fun runProfile(p: Profile) {
        // REQ-APP-027: a Profile that is off sends nothing; its queue waits on disk.
        if (!p.enabled) return
        val now = clock.now()
        // After a reboot the waits go on in this boot's time.
        sendStates.update(p.id) { it.inBootOf(now) }
        val s = sendStates.get(p.id)
        if (!canSend(p.id)) {
            // Revoked, credential lost or not paired: no call and no retry loop (REQ-APP-030, REQ-APP-030a).
            if (store.pendingCount(p.id) > 0 && s.queue.stopped == null) flush(p)
            return
        }
        val flushQueue: suspend () -> Unit = {
            step(p, { it.copy(queue = it.queue.after(Flush.Retry(FAILED_HERE, 0), clock.now(), random)) }) { flush(p) }
        }
        val flushed = store.pendingCount(p.id) > 0 && s.queue.retry?.over(now) != false
        if (flushed) flushQueue()
        val due = HeartbeatSender.untilDue(p, s.heartbeat, now)
        if (due != null && due.isZero) {
            step(p, { it.copy(heartbeat = it.heartbeat.after(Beat.Failed(FAILED_HERE), false, p.heartbeat.intervalSec, clock.now(), random)) }) {
                record(p, heartbeats.send(currentOf(p), test = false), test = false, queueTried = flushed)
            }
            // A heartbeat that got through ended the queue's backoff: the queue goes now.
            if (!flushed && store.pendingCount(p.id) > 0 && sendStates.get(p.id).queue.retry == null) flushQueue()
        }
        if (canSend(p.id)) cards(p)
    }

    /** One call for [p]; a failure on the phone itself backs off like one of the target's. */
    private suspend fun step(p: Profile, failed: (ProfileSendState) -> ProfileSendState, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("profile_send_failed", e, "profile_id" to p.id)
            sendStates.update(p.id, failed)
        }
    }

    private suspend fun flush(p: Profile) {
        val before = sendStates.get(p.id)
        val flush = reports.flush(p.id)
        sendStates.update(p.id) { it.copy(queue = it.queue.after(flush, clock.now(), random)) }
        if (flush.sentCount() > 0) {
            targetBack(p.id, before)
            onQueueChanged()
        }
    }

    private fun ProfileSendState.inBootOf(now: Moment) = copy(
        queue = queue.copy(retry = queue.retry?.inBootOf(now)),
        heartbeat = heartbeat.copy(since = heartbeat.since?.inBootOf(now), retry = heartbeat.retry?.inBootOf(now)),
        cards = cards?.inBootOf(now),
    )

    /** Calls can be made for [profileId] now, or are to be retried (the credential store out of service, T4.34). */
    private fun canSend(profileId: String): Boolean {
        val access = try {
            connections.sendAccess(profileId)
        } catch (e: RuntimeException) {
            log.error("send_access_failed", e, "profile_id" to profileId)
            SendAccess.StoreUnavailable
        }
        return when (access) {
            is SendAccess.Ready -> !access.revoked
            SendAccess.StoreUnavailable -> true
            else -> false
        }
    }

    private fun Flush.sentCount() = when (this) {
        is Flush.Done -> sent
        is Flush.Retry -> sent
        is Flush.Stopped -> sent
    }

    /** The Profile as it is now: a flush before may have marked it revoked. */
    private fun currentOf(p: Profile): Profile = profiles.profiles.value.firstOrNull { it.id == p.id } ?: p

    /**
     * A heartbeat that got through ends the queue's backoff ([QueueStatus.targetReached]), unless the
     * queue was tried in this same run ([queueTried]): its failure is the newer news.
     */
    private fun record(p: Profile, beat: Beat, test: Boolean, queueTried: Boolean) {
        val before = sendStates.get(p.id)
        sendStates.update(p.id) {
            val now = clock.now()
            it.copy(
                heartbeat = it.heartbeat.after(beat, test, p.heartbeat.intervalSec, now, random),
                queue = if (beat is Beat.Sent && !queueTried) it.queue.targetReached(now) else it.queue,
            )
        }
        if (beat is Beat.Sent) targetBack(p.id, before)
    }

    /**
     * Sets the wake-up for the next queue or heartbeat that is due. What is due now wakes the app after
     * [GUARD]: when a run starts, that covers a process that ends during it; when one ends, it is for
     * whatever the run couldn't settle, so wake-ups never follow each other without a pause.
     */
    private fun schedule() {
        // Outside the lock: the credential store can be slow, and a report being queued doesn't wait for it.
        val sending = profiles.profiles.value.filter { it.enabled && canSend(it.id) }
        synchronized(wakeLock) {
            val next = nextWake(sending)
            wake { jobs.set(next) }
            soon?.cancel()
            // The scheduler can be half a minute late; while the process lives, a short wait is kept here (T10.40).
            soon = if (next != null && next < GUARD) scope.launch { delay(next.toMillis() + 1); kick() } else null
        }
    }

    private fun nextWake(sending: List<Profile>): Duration? {
        val now = clock.now()
        val states = sendStates.all()
        var next: Duration? = null
        fun consider(left: Duration) {
            val d = if (left.isZero) GUARD else left
            if (next.let { it == null || d < it }) next = d
        }
        for (p in sending) {
            val s = states[p.id] ?: ProfileSendState()
            if (store.pendingCount(p.id) > 0) consider(s.queue.retry?.remaining(now) ?: Duration.ZERO)
            HeartbeatSender.untilDue(p, s.heartbeat, now)?.let(::consider)
            s.cards?.let { consider(it.remaining(now)) }
        }
        return next
    }

    /** A scheduler that refuses must not stop a report from being queued or sent. */
    private fun wake(set: () -> Unit) {
        try {
            set()
        } catch (e: RuntimeException) {
            log.error("send_job_not_set", e)
        }
    }

    private fun publish() {
        statesFlow.value = sendStates.all()
        sentFlow.value = store.sent()
        queuedFlow.value = store.queued()
        val here = againable()
        val waiting = store.sendingAgain()
        val kept = store.canSendAgain()
        againFlow.value = when {
            here.any { it.first in waiting } -> SendAgain.RUNNING
            here.any { it in kept } -> SendAgain.POSSIBLE
            else -> SendAgain.NOTHING
        }
    }

    /** Waits until everything started before this call is done; for tests without [start]. */
    suspend fun idle() {
        while (true) scope.coroutineContext.job.children.filter { it != soon }.toList().ifEmpty { return }.joinAll()
    }

    /** The current [QueueStatus] of [profileId]; for tests. */
    fun queueStatus(profileId: String): QueueStatus = sendStates.get(profileId).queue

    companion object {
        /** The wake-up that covers a run: if the process ends during it, sending goes on after this. */
        val GUARD: Duration = Duration.ofMinutes(1)

        /** How often a Profile asks for its Cards: well inside the day for which a Session holds its amount (T4.73). */
        val CARDS_EVERY: Duration = Duration.ofHours(6)

        /** At least this between two times, also when the target was away. */
        val CARDS_PAUSE: Duration = Duration.ofHours(1)
        val CARDS_RETRY: Duration = Duration.ofMinutes(30)

        /** The random parts: not every phone asks, and sends again, in the minute a target is back. */
        val CARDS_SPREAD: Duration = Duration.ofMinutes(10)
        val BACK_SPREAD: Duration = Duration.ofMinutes(5)

        /** The phone's clock against the target's, both ways. */
        val CLOCK_MARGIN: Duration = Duration.ofHours(1)

        /** Not a contract code: the phone itself failed around the call (its database, its Keystore). */
        private val FAILED_HERE = SendError.Answer(0, "FAILED_ON_PHONE", "")
    }
}

/** What [SendingService.sendAgain] can do now. */
enum class SendAgain { NOTHING, POSSIBLE, RUNNING }
