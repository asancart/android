package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.ErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Pair, Cards refresh and removal as the Profile screens start and watch them (T4.22). They run in
 * [scope], which outlives a screen: a rotated or closed screen neither stops nor repeats a Pair, and
 * shows the running one when it is back. One of each at a time per Profile, so a double tap is one call.
 *
 * **A lost answer to Pair.** The code is used once, so when the target's answer never arrives, or the
 * process ends while waiting for it, the target may have paired a Device whose credential nobody has.
 * [journal] says so before each Pair is sent, on disk; what it still holds at the next start was cut
 * short. [leftovers] are the Profiles this happened to: the user makes a new code, and is told to
 * remove the extra Device in the dashboard, which may also count against the Plan's limit.
 */
class ProfileTasks(
    private val scope: CoroutineScope,
    private val profiles: ProfileRepository,
    private val connections: ProfileConnections,
    private val journal: PairJournal,
    private val events: EventSink = EventSink { _, _ -> },
    private val clock: () -> Instant = Instant::now,
) {
    private val pairs = MutableStateFlow<Map<String, PairState>>(emptyMap())
    private val removals = MutableStateFlow<Map<String, RemoveState>>(emptyMap())
    private val refreshes = MutableStateFlow<Map<String, RefreshState>>(emptyMap())
    private val left = MutableStateFlow(cutShort())

    val pairing: StateFlow<Map<String, PairState>> = pairs.asStateFlow()
    val removing: StateFlow<Map<String, RemoveState>> = removals.asStateFlow()
    val refreshing: StateFlow<Map<String, RefreshState>> = refreshes.asStateFlow()

    /** Profiles whose target may list a Device this phone has no credential for. */
    val leftovers: StateFlow<Set<String>> = left.asStateFlow()

    /** Starts a Pair ([ProfileConnections.pair]); false when one is already running for this Profile. */
    fun pair(profileId: String, code: String, deviceName: String): Boolean {
        if (!pairs.begin(profileId, PairState.Running)) return false
        scope.launch {
            val lostBefore = profileId in left.value
            val before = deviceId(profileId)
            val result = try {
                journal.put(profileId, PairJournal.Entry(lostBefore, before))
                connections.pair(profileId, code, deviceName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never its message. It is not known how far the Pair got.
                events.event("pair_failed", "profile_id" to profileId, "reason" to e.javaClass.simpleName)
                ApiResult.Unreachable(e.javaClass.simpleName, maybeReceived = true)
            }
            val state = if (result is ApiResult.Ok) PairState.Done else PairState.Failed(PairFailure.of(result, lostBefore))
            setLeftover(profileId, lostBefore || (state as? PairState.Failed)?.why?.mayBeListed == true)
            // What an earlier refresh said was about the old pairing.
            if (state == PairState.Done) refreshes.update { if (it[profileId] == RefreshState.Running) it else it - profileId }
            pairs.update { it + (profileId to state) }
        }
        return true
    }

    /** The screen has shown the last Pair's result, or the user changed the code. A running one stays. */
    fun clearPair(profileId: String) = pairs.update { if (it[profileId] == PairState.Running) it else it - profileId }

    /** The user looked for the extra Device in the dashboard. */
    fun leftoverChecked(profileId: String) {
        if (pairs.value[profileId] != PairState.Running) setLeftover(profileId, false)
    }

    /** Starts a Cards refresh (REQ-APP-040); false when one is running for this Profile. */
    fun refresh(profileId: String): Boolean {
        if (!refreshes.begin(profileId, RefreshState.Running)) return false
        scope.launch {
            val state = try {
                val r = connections.refreshCards(profileId)
                if (r is ApiResult.Ok) RefreshState.Done(clock()) else RefreshState.Failed(r)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                events.event("cards_refresh_failed", "profile_id" to profileId, "reason" to e.javaClass.simpleName)
                RefreshState.PhoneStorage
            }
            refreshes.update { it + (profileId to state) }
        }
        return true
    }

    /**
     * Starts a removal ([ProfileConnections.remove]); false when one is running for this Profile. A
     * [leftovers] Profile's extra Device stays listed whatever Unpair answers.
     */
    fun remove(profileId: String, evenIfUnpairFails: Boolean): Boolean {
        if (!removals.begin(profileId, RemoveState.Running)) return false
        scope.launch {
            val extra = profileId in left.value
            val state = try {
                when (val r = connections.remove(profileId, evenIfUnpairFails)) {
                    is Removal.Removed -> RemoveState.Removed(r.deviceStillListed || extra)
                    Removal.AlreadyRemoved -> RemoveState.Removed(deviceStillListed = false)
                    is Removal.UnpairFailed -> RemoveState.UnpairFailed(r.failure)
                    Removal.CredentialLost -> RemoveState.CredentialLost
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                events.event("profile_remove_failed", "profile_id" to profileId, "reason" to e.javaClass.simpleName)
                RemoveState.PhoneStorage
            }
            if (state is RemoveState.Removed) {
                setLeftover(profileId, false)
                pairs.update { it - profileId }
                refreshes.update { it - profileId }
            }
            removals.update { it + (profileId to state) }
        }
        return true
    }

    /** The user has read the removal's result. A running one stays. */
    fun clearRemoval(profileId: String) = removals.update { if (it[profileId] == RemoveState.Running) it else it - profileId }

    private fun <S> MutableStateFlow<Map<String, S>>.begin(id: String, running: S): Boolean {
        while (true) {
            val now = value
            if (now[id] == running) return false
            if (compareAndSet(now, now + (id to running))) return true
        }
    }

    private fun setLeftover(profileId: String, on: Boolean) {
        if (on) journal.put(profileId, PairJournal.LEFTOVER) else journal.remove(profileId)
        left.update { if (on) it + profileId else it - profileId }
    }

    private fun deviceId(profileId: String): String? = profiles.profiles.value.firstOrNull { it.id == profileId }?.connection?.deviceId

    /** What the last process left in [journal]: a Pair it didn't see the end of, unless the Profile did get paired. */
    private fun cutShort(): Set<String> = buildSet {
        for ((id, entry) in journal.all()) {
            val profile = profiles.profiles.value.firstOrNull { it.id == id }
            val paired = entry != PairJournal.LEFTOVER && profile?.connection?.deviceId.let { it != null && it != entry.deviceId }
            if (profile == null || (paired && !entry.lostBefore)) {
                journal.remove(id)
            } else {
                if (entry != PairJournal.LEFTOVER) events.event("pair_cut_short", "profile_id" to id, "paired" to paired)
                journal.put(id, PairJournal.LEFTOVER)
                add(id)
            }
        }
    }
}

/** Pairs on their way, by Profile id, on disk; written before Pair is sent. Holds no code and no credential. */
interface PairJournal {
    /** [deviceId]: the Profile's pairing before this Pair; [lostBefore]: it was a leftover already. */
    data class Entry(val lostBefore: Boolean, val deviceId: String?)

    fun all(): Map<String, Entry>

    /** Durable when it returns. */
    fun put(profileId: String, entry: Entry)

    fun remove(profileId: String)

    companion object {
        /** No Pair is running, and a Device may be listed that this phone knows nothing of. */
        val LEFTOVER = Entry(lostBefore = true, deviceId = null)
    }
}

/** For tests and previews. */
class InMemoryPairJournal : PairJournal {
    private val map = java.util.concurrent.ConcurrentHashMap<String, PairJournal.Entry>()

    override fun all(): Map<String, PairJournal.Entry> = map.toMap()

    override fun put(profileId: String, entry: PairJournal.Entry) {
        map[profileId] = entry
    }

    override fun remove(profileId: String) {
        map.remove(profileId)
    }
}

sealed interface PairState {
    data object Running : PairState

    data class Failed(val why: PairFailure) : PairState

    data object Done : PairState
}

/** Why a Pair failed, as the user needs to know it: whether the code is still good and what to do next. */
sealed interface PairFailure {
    /** The target may list a Device this phone has no credential for. */
    val mayBeListed: Boolean get() = false

    /**
     * PAIRING_INVALID: unknown, used or expired. [afterLostAnswer]: an earlier Pair of this Profile had no
     * answer, so that one most likely used the code up.
     */
    data class CodeRefused(val afterLostAnswer: Boolean) : PairFailure

    /** PLAN_LIMIT: the Account has as many Devices as its Plan allows. The code stays unused. */
    data object DeviceLimit : PairFailure

    /** RATE_LIMITED; the code stays unused. */
    data class TooManyTries(val retryAfterSec: Long?) : PairFailure

    /** VALIDATION_FAILED: the target takes no such device name (the only field the user fills in besides the code). */
    data object NameRefused : PairFailure

    /** No connection: nothing was sent, the code stays unused. */
    data object NotReached : PairFailure

    /** The request went out and no usable answer came back. */
    data object AnswerLost : PairFailure {
        override val mayBeListed get() = true
    }

    /** The phone's credential store can't save right now; nothing was sent, the code stays unused (T4.34). */
    data object StoreBusy : PairFailure

    /** Paired, not stored on the phone, and undone: the code is used up, no Device is left (T4.34). */
    data object NotStoredUndone : PairFailure

    /** Paired, not stored on the phone and not undone (T4.34). */
    data object NotStored : PairFailure {
        override val mayBeListed get() = true
    }

    /** A success that isn't the documented answer (REQ-DEV-030). */
    data object BadAnswer : PairFailure {
        override val mayBeListed get() = true
    }

    /** The Profile was removed meanwhile. */
    data object ProfileGone : PairFailure

    /** Any other error answer: its status, and the target's own [message], if any. */
    data class Refused(val httpStatus: Int, val message: String) : PairFailure

    companion object {
        /** Gateway errors come from a proxy that gave up waiting: the service behind it may have paired. */
        private val GATEWAY = setOf(502, 504)

        fun of(r: ApiResult<*>, lostBefore: Boolean): PairFailure = when (r) {
            is ApiResult.Error -> when {
                r.code == ErrorCode.PAIRING_INVALID -> CodeRefused(lostBefore)
                r.code == ErrorCode.PLAN_LIMIT -> DeviceLimit
                r.code == ErrorCode.RATE_LIMITED -> TooManyTries(r.retryAfterSec)
                r.code == ErrorCode.VALIDATION_FAILED -> NameRefused
                r.code == ErrorCode.CREDENTIAL_STORE_UNAVAILABLE -> if (r.httpStatus == ApiResult.Error.NO_REQUEST) StoreBusy else NotStoredUndone
                r.code == ErrorCode.CREDENTIAL_NOT_STORED -> NotStored
                r.code == ErrorCode.PROFILE_NOT_FOUND -> ProfileGone
                r.code == ErrorCode.INVALID_RESPONSE -> BadAnswer
                r.httpStatus in GATEWAY -> AnswerLost
                else -> Refused(r.httpStatus, r.message)
            }
            is ApiResult.Unreachable -> if (r.maybeReceived) AnswerLost else NotReached
            // Pair takes no credential, and Ok is no failure.
            ApiResult.NoCredential, is ApiResult.Ok -> BadAnswer
        }
    }
}

sealed interface RefreshState {
    data object Running : RefreshState

    data class Done(val at: Instant) : RefreshState

    data class Failed(val result: ApiResult<*>) : RefreshState

    /** The phone couldn't write the Profile down. */
    data object PhoneStorage : RefreshState
}

sealed interface RemoveState {
    data object Running : RemoveState

    /** The Profile is gone; [deviceStillListed] as in [Removal.Removed]. */
    data class Removed(val deviceStillListed: Boolean) : RemoveState

    /** Kept: Unpair failed ([Removal.UnpairFailed]). Try again, or remove it anyway. */
    data class UnpairFailed(val failure: ApiResult<Unit>) : RemoveState

    /** Kept: Unpair can't be called ([Removal.CredentialLost]). */
    data object CredentialLost : RemoveState

    /** The phone couldn't write the removal down. */
    data object PhoneStorage : RemoveState
}
