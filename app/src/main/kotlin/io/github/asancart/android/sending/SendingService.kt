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
import io.github.asancart.android.core.queue.Flush
import io.github.asancart.android.core.queue.QueueStatus
import io.github.asancart.android.core.queue.ReportSender
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.log.AppLog
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import kotlin.random.Random

/**
 * Sending on the phone (T4.4): each Profile's outgoing queue (REQ-APP-013, REQ-DEV-011) and its
 * periodic heartbeat (REQ-APP-004, REQ-DEV-003), plus the test heartbeat (REQ-APP-028).
 *
 * [runDue] sends every queue whose retry time has come and every heartbeat that is due, then asks
 * [jobs] to wake the app at the next such time once a network is up. That job is persisted, so it
 * survives a reboot, and it waits for a network, so nothing is tried in airplane mode; when the
 * network returns the job runs and the queue flushes. A queued report also sends at once ([kick]).
 * The queue itself is on disk ([CaptureStore]); an item leaves it only with a result, and a resend
 * keeps its `client_report_id`, so a report reaches the target once (REQ-DEV-010).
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
    /** A Profile became revoked, by any call's `401` (REQ-APP-030: one notification). */
    private val onRevoked: (Profile) -> Unit = {},
    private val clock: () -> Instant = Instant::now,
    private val random: Random = Random.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> log.error("sending_failed", e) })
    private val mutex = Mutex()

    private val statesFlow = MutableStateFlow<Map<String, ProfileSendState>>(emptyMap())
    private val sentFlow = MutableStateFlow<List<SentReport>>(emptyList())
    private val queuedFlow = MutableStateFlow<List<Pair<String, TransferReport>>>(emptyList())

    /** Per Profile id: retry state and last error, last SMS, last heartbeat (REQ-APP-014, REQ-APP-029). */
    val states: StateFlow<Map<String, ProfileSendState>> = statesFlow.asStateFlow()

    /** Reports the targets answered, newest first (Activity). */
    val sent: StateFlow<List<SentReport>> = sentFlow.asStateFlow()

    /** Reports waiting, oldest first, with their Profile id (Activity). */
    val queued: StateFlow<List<Pair<String, TransferReport>>> = queuedFlow.asStateFlow()

    private val reports = ReportSender(
        store = store,
        access = connections::sendAccess,
        onUnauthorized = { id, device -> connections.markRevokedFor(id, device) },
        events = { name, fields -> log.info(name, *fields) },
        clock = clock,
    )

    private val heartbeats = HeartbeatSender(
        access = connections::sendAccess,
        appVersion = appVersion,
        queueLength = store::pendingCount,
        lastSmsAt = { id -> store.profileStates()[id]?.lastSmsAt },
        onUnauthorized = { id, device -> connections.markRevokedFor(id, device) },
        onAccepted = { id, device, wasRevoked -> if (wasRevoked) connections.clearRevoked(id, device) },
        events = { name, fields -> log.info(name, *fields) },
        clock = clock,
    )

    /** App start: show the state, run what is due, and run again whenever a Profile changes. */
    fun start() {
        // Only a change seen while the app runs: one already revoked at start was told before. Read
        // now, before the first run, so a 401 in that run is a change too.
        var revoked = profiles.profiles.value.filter { it.revoked }.map { it.id }.toSet()
        scope.launch { publish() }
        kick()
        scope.launch {
            profiles.profiles.collect { list ->
                val now = list.filter { it.revoked }
                for (p in now) if (p.id !in revoked) onRevoked(p)
                revoked = now.map { it.id }.toSet()
            }
        }
        scope.launch {
            // Switch, pairing, revoked state or heartbeat setting changed: queues and heartbeats follow.
            profiles.profiles.map { list -> list.map { Triple(it.id, it.connection, Pair(it.enabled, it.heartbeat)) } }
                .distinctUntilChanged().drop(1).collect { kick() }
        }
    }

    /** Run now: a report was queued, a Profile changed, or the network came back. */
    fun kick(): Job = scope.launch { runDue() }

    /**
     * REQ-APP-013 "flush when the network returns": queues that failed for want of a network are
     * tried at once, not after their backoff.
     */
    fun onNetworkAvailable(): Job = scope.launch {
        for ((id, s) in store.profileStates()) {
            if (s.queue.lastError is SendError.Unreachable && s.queue.nextAttemptAt != null) store.setQueueStatus(id, s.queue.copy(nextAttemptAt = clock()))
        }
        runDue()
    }

    /** The job's run: everything due, then [done] (the job finishes), then the next wake-up. */
    fun runFromJob(done: () -> Unit): Job = scope.launch {
        try {
            runDue(fromJob = true)
        } finally {
            done()
            jobs.finished()
            schedule()
        }
    }

    /**
     * REQ-APP-028 «ارسال سیگنال آزمایشی», and «دوباره امتحان کن» on a revoked Profile (REQ-APP-030):
     * one heartbeat at once. Never a Transfer Report. On success after a revoke, the queue flushes.
     */
    suspend fun test(profileId: String): Beat {
        val profile = profiles.profiles.value.firstOrNull { it.id == profileId } ?: return Beat.NotSent(Beat.Why.GONE)
        val beat = heartbeats.send(profile, test = true)
        record(profileId, beat)
        publish()
        if (beat is Beat.Sent) kick()
        return beat
    }

    suspend fun runDue(fromJob: Boolean = false) {
        mutex.withLock {
            val now = clock()
            val states = store.profileStates()
            for (p in profiles.profiles.value) {
                val s = states[p.id] ?: ProfileSendState()
                // REQ-APP-027: a Profile that is off sends nothing; its queue waits on disk.
                if (!p.enabled) continue
                if (!canSend(p.id)) {
                    // Revoked, credential lost or not paired: no call and no retry loop (REQ-APP-030, REQ-APP-030a).
                    if (store.pendingCount(p.id) > 0 && s.queue.stopped == null) store.setQueueStatus(p.id, s.queue.after(reports.flush(p.id), clock(), random))
                    continue
                }
                val at = s.queue.nextAttemptAt
                if (store.pendingCount(p.id) > 0 && (at == null || !at.isAfter(now))) {
                    val flush = reports.flush(p.id)
                    store.setQueueStatus(p.id, s.queue.after(flush, clock(), random))
                    if (flush.sentCount() > 0) onQueueChanged()
                }
                val due = HeartbeatSender.nextDue(p, s.lastHeartbeatAt, s.heartbeatFailedAt)
                if (due != null && !due.isAfter(now)) record(p.id, heartbeats.send(currentOf(p), test = false))
            }
            // Profiles removed meanwhile keep nothing here (CaptureStore.deleteProfileData).
            publish()
        }
        if (!fromJob) schedule()
    }

    /** Calls can be made for [profileId] now, or are to be retried (the credential store out of service, T4.34). */
    private fun canSend(profileId: String): Boolean = when (val a = connections.sendAccess(profileId)) {
        is SendAccess.Ready -> !a.revoked
        SendAccess.StoreUnavailable -> true
        else -> false
    }

    private fun Flush.sentCount() = when (this) {
        is Flush.Done -> sent
        is Flush.Retry -> sent
        is Flush.Stopped -> sent
    }

    /** The Profile as it is now: a flush before may have marked it revoked. */
    private fun currentOf(p: Profile): Profile = profiles.profiles.value.firstOrNull { it.id == p.id } ?: p

    private fun record(profileId: String, beat: Beat) {
        when (beat) {
            is Beat.Sent -> store.setHeartbeatSent(profileId, beat.at)
            is Beat.Failed -> store.setHeartbeatFailed(profileId, clock(), beat.error)
            is Beat.Revoked -> store.setHeartbeatFailed(profileId, clock(), beat.error)
            is Beat.NotSent -> Unit
        }
    }

    /** The next time a queue or heartbeat is due; the job wakes the app then, once a network is up. */
    private fun schedule() {
        val now = clock()
        val states = store.profileStates()
        var next: Instant? = null
        fun consider(t: Instant) {
            if (next == null || t < next) next = t
        }
        for (p in profiles.profiles.value) {
            if (!p.enabled || !canSend(p.id)) continue
            val s = states[p.id] ?: ProfileSendState()
            if (store.pendingCount(p.id) > 0) consider(s.queue.nextAttemptAt ?: now)
            HeartbeatSender.nextDue(p, s.lastHeartbeatAt, s.heartbeatFailedAt)?.let(::consider)
        }
        jobs.schedule(next, now)
    }

    private fun publish() {
        statesFlow.value = store.profileStates()
        sentFlow.value = store.sent()
        queuedFlow.value = store.queued()
    }

    /** The current [QueueStatus] of [profileId]; for tests. */
    fun queueStatus(profileId: String): QueueStatus = store.profileStates()[profileId]?.queue ?: QueueStatus()
}
