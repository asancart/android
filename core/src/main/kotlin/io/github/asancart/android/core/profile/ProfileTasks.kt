package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.ErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Pair, Cards refresh and removal as the Profile screens start and watch them (T4.22). They run in
 * [scope], which outlives a screen: a rotated or closed screen neither stops nor repeats a Pair, and
 * shows the running one when it is back. One of each at a time per Profile, so a double tap is one call.
 *
 * **A lost answer to Pair.** The code is used once, so when the target's answer never arrives, or the
 * process ends while waiting for it, the target may have paired a Device whose credential nobody has.
 * [journal] says so before each Pair is sent, on disk; what it still holds at the next start was cut
 * short. [leftovers] are the Profiles this happened to: the user makes a new code, and is told to
 * remove the extra Device in the dashboard, which may also count against the Plan's limit. The same
 * for a Profile whose credential was lost: paired again, its old Device stays listed, still active.
 *
 * The note doesn't depend on the Profile: when that is removed, or gets another service, it goes on in
 * [elsewhere] until the user has read it, also after a restart (qa-91 S1).
 *
 * **A credential that a new Pair replaces** (T4.56): the target refused it, by a revoke or by a fault. If it
 * was a fault, its Device is still active; Unpair with it is tried once, whatever comes of it.
 */
class ProfileTasks(
    private val scope: CoroutineScope,
    private val profiles: ProfileRepository,
    private val connections: ProfileConnections,
    private val journal: PairJournal,
    private val events: EventSink = EventSink { _, _ -> },
    private val clock: () -> Instant = Instant::now,
    /** Before a Profile is paired again: what waits is noted for the Shop it has now. False: the phone can't store that, and nothing is sent. */
    private val beforePair: (Profile) -> Boolean = { true },
) {
    private val pairs = MutableStateFlow<Map<String, PairState>>(emptyMap())
    private val removals = MutableStateFlow<Map<String, RemoveState>>(emptyMap())
    private val refreshes = MutableStateFlow<Map<String, RefreshState>>(emptyMap())

    /** By Profile id: the only code whose answers were lost, in memory only. If it works later, nothing had used it up. */
    private val lostCodes = ConcurrentHashMap<String, String>()

    /** By Profile id: the name of the Device this process paired last. A removal can wait for that Pair. */
    private val pairedAs = ConcurrentHashMap<String, String>()
    private val away = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    private val left = MutableStateFlow(cutShort())

    val pairing: StateFlow<Map<String, PairState>> = pairs.asStateFlow()
    val removing: StateFlow<Map<String, RemoveState>> = removals.asStateFlow()
    val refreshing: StateFlow<Map<String, RefreshState>> = refreshes.asStateFlow()

    /** By Profile id: its service may list a Device of this phone that nothing here uses. */
    val leftovers: StateFlow<Map<String, Leftover>> = left.asStateFlow()

    /** The same for services that no Profile's [leftovers] tell of any more: base URL to the Devices' names. */
    val elsewhere: StateFlow<Map<String, Set<String>>> = away.asStateFlow()

    /** Starts a Pair ([ProfileConnections.pair]); false when one is already running for this Profile. */
    fun pair(profileId: String, code: String, deviceName: String): Boolean {
        if (!pairs.begin(profileId, PairState.Running)) return false
        scope.launch {
            val profile = find(profileId)
            if (profile == null) {
                pairs.update { it + (profileId to PairState.Failed(PairFailure.ProfileGone)) }
                return@launch
            }
            val service = profile.target.baseUrl
            // A note about the service this Profile had before goes its own way.
            left.value[profileId]?.takeIf { it.service != service }?.let {
                addElsewhere(it.service, it.names)
                setLeftover(profileId, null)
            }
            val before = left.value[profileId]
            val running = PairJournal.Running(profile.connection?.deviceId, connections.credentialLost(profileId), deviceName, profile.connection?.deviceName)
            val unpairOld = connections.oldPairing(profile)
            var sent = false
            val result = try {
                sent = beforePair(profile) && journal.put(profileId, PairJournal.Entry(service, before, running))
                // Without the note on disk, a lost answer could be forgotten: nothing is sent (qa-91 S3).
                if (sent) connections.pair(profileId, code, deviceName) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never its message. It is not known how far the Pair got.
                events.event("pair_failed", "profile_id" to profileId, "reason" to e.javaClass.simpleName)
                ApiResult.Unreachable(e.javaClass.simpleName, maybeReceived = sent)
            }
            if (result == null) events.event("pair_failed", "profile_id" to profileId, "reason" to "pairing_note_not_stored")
            val state = when (result) {
                null -> PairState.Failed(PairFailure.PhoneStorage)
                is ApiResult.Ok -> PairState.Done
                else -> PairState.Failed(PairFailure.of(result, lostBefore = before?.answerLost == true))
            }
            if (state == PairState.Done) pairedAs[profileId] = deviceName
            val now = (result as? ApiResult.Ok)?.value
            val old = profile.connection?.shop
            moved.update { if (now != null && old != null && now.connection?.shop?.id != old.id && now.cardBindings.size < profile.cardBindings.size) it + (profileId to old.name) else it - profileId }
            val why = (state as? PairState.Failed)?.why
            val note = when {
                why?.mayBeListed == true -> running.lostAnswer(service, before)
                // The same code worked after all, and it works once: no other Device came of it (qa-91).
                state == PairState.Done -> running.paired(service, before.takeIf { lostCodes[profileId] != code })
                else -> before
            }
            if (why == PairFailure.AnswerLost && (before == null || lostCodes[profileId] == code)) {
                lostCodes[profileId] = code
            } else if (state == PairState.Done || why?.mayBeListed == true) {
                lostCodes -= profileId
            }
            setLeftover(profileId, note)
            // What an earlier refresh said was about the old pairing.
            if (state == PairState.Done) refreshes.update { if (it[profileId] == RefreshState.Running) it else it - profileId }
            pairs.update { it + (profileId to state) }
            if (state == PairState.Done) {
                // The user doesn't wait for these. The new Device has been heard of then: the extra one hasn't.
                quietly(profileId) { unpairOld?.invoke() }
                if (note != null) quietly(profileId) { connections.refreshCards(profileId) }
            }
        }
        return true
    }

    private suspend fun quietly(profileId: String, block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        events.event("after_pair_failed", "profile_id" to profileId, "reason" to e.javaClass.simpleName)
    }

    private val moved = MutableStateFlow<Map<String, String>>(emptyMap())

    /** By Profile id: the name of the Shop whose Card Bindings went with the last Pair, so the Profile is off now (T4.80). */
    val movedFrom: StateFlow<Map<String, String>> = moved.asStateFlow()

    fun movedRead(profileId: String) = moved.update { it - profileId }

    /** The screen has shown the last Pair's result, or the user changed the code. A running one stays. */
    fun clearPair(profileId: String) = pairs.update { if (it[profileId] == PairState.Running) it else it - profileId }

    /** The user looked for the extra Device in the dashboard. */
    fun leftoverChecked(profileId: String) {
        if (pairs.value[profileId] != PairState.Running) setLeftover(profileId, null)
    }

    /** The user has read the note about [service] in [elsewhere]. */
    fun elsewhereRead(service: String) {
        journal.remove(ELSEWHERE + service)
        away.update { it - service }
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
     * [leftovers] Profile's extra Device stays listed whatever Unpair answers. A Device that may stay
     * listed is told of in [elsewhere].
     */
    fun remove(profileId: String, evenIfUnpairFails: Boolean): Boolean {
        if (!removals.begin(profileId, RemoveState.Running)) return false
        scope.launch {
            val before = find(profileId)
            val state = try {
                when (val r = connections.remove(profileId, evenIfUnpairFails)) {
                    is Removal.Removed -> {
                        // It may have waited for a Pair: only that one's end says if an answer was lost (qa-91 S1).
                        pairs.first { it[profileId] != PairState.Running }
                        val extra = left.value[profileId]
                        // The new notes before the Profile's goes, should the process end in between.
                        if (before != null && r.deviceStillListed) addElsewhere(before.target.baseUrl, setOfNotNull(pairedAs[profileId] ?: before.connection?.deviceName))
                        if (extra != null) addElsewhere(extra.service, extra.names)
                        RemoveState.Removed(r.deviceStillListed || extra != null)
                    }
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
                setLeftover(profileId, null)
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

    private fun setLeftover(profileId: String, note: Leftover?) {
        if (note != null) {
            journal.put(profileId, PairJournal.Entry(note.service, note))
        } else {
            journal.remove(profileId)
            lostCodes -= profileId
        }
        left.update { if (note != null) it + (profileId to note) else it - profileId }
    }

    private fun addElsewhere(service: String, names: Set<String>) {
        val all = away.updateAndGet { it + (service to it[service].orEmpty() + names) }.getValue(service)
        journal.put(ELSEWHERE + service, PairJournal.Entry(service, Leftover(service, all, answerLost = false)))
    }

    private fun find(profileId: String): Profile? = profiles.profiles.value.firstOrNull { it.id == profileId }

    /** What the last process left in [journal]: a Pair it didn't see the end of, unless the Profile did get paired. */
    private fun cutShort(): Map<String, Leftover> = buildMap {
        for ((id, entry) in journal.all()) {
            if (id.startsWith(ELSEWHERE)) {
                away.update { it + (entry.service to entry.left?.names.orEmpty()) }
                continue
            }
            val profile = find(id)
            if (profile == null) {
                val note = entry.running?.lostAnswer(entry.service, entry.left) ?: entry.left
                addElsewhere(entry.service, note?.names.orEmpty())
                journal.remove(id)
                continue
            }
            val note = entry.running?.let { running ->
                val paired = profile.connection?.deviceId.let { it != null && it != running.deviceId }
                events.event("pair_cut_short", "profile_id" to id, "paired" to paired)
                if (paired) running.paired(entry.service, entry.left) else running.lostAnswer(entry.service, entry.left)
            } ?: entry.left.takeIf { entry.running == null }
            if (note == null) {
                journal.remove(id)
            } else {
                journal.put(id, PairJournal.Entry(note.service, note))
                put(id, note)
            }
        }
    }

    private companion object {
        /** Before a service in [journal]'s keys; Profile ids are UUIDs. */
        const val ELSEWHERE = "elsewhere:"
    }
}

/**
 * The service at [service] (its base URL) may list a Device of this phone that nothing here uses, under
 * one of [names]. [answerLost]: the answer to a Pair never came. [replaced]: the credential of the old
 * pairing was lost, and a new one took its place (qa-91 S2).
 *
 * The phone can't ask which Devices are listed, and another phone may have the same name. So the user is
 * told how to recognise the extra one (it hears nothing more from it), never to revoke by name or age
 * alone (T4.56).
 */
data class Leftover(val service: String, val names: Set<String>, val answerLost: Boolean, val replaced: Boolean = false)

/** Whether a Profile other than [exceptId] has a Device in use at [service] (a base URL). */
fun List<Profile>.worksAt(service: String, exceptId: String? = null): Boolean =
    any { it.id != exceptId && it.paired && !it.revoked && it.target.baseUrl == service }

/**
 * Pairs on their way, and Devices that may be listed for nothing, on disk; written before Pair is sent.
 * Holds no code and no credential.
 */
interface PairJournal {
    /** [left]: what was to be told of already; [running]: a Pair is on its way. */
    data class Entry(val service: String, val left: Leftover? = null, val running: Running? = null)

    /**
     * The Profile's pairing before this Pair ([deviceId], [oldName]), whether its credential was lost
     * (REQ-APP-030a), and the name this Pair was sent with ([newName]).
     */
    data class Running(val deviceId: String?, val credentialLost: Boolean, val newName: String, val oldName: String? = null) {
        /** The note when this Pair's answer was lost, [before] being the one there was. */
        fun lostAnswer(service: String, before: Leftover?) = Leftover(service, before?.names.orEmpty() + newName, answerLost = true, replaced = before?.replaced == true)

        /** The note when this Pair worked. */
        fun paired(service: String, before: Leftover?) =
            if (credentialLost) Leftover(service, before?.names.orEmpty() + setOfNotNull(oldName), answerLost = before?.answerLost == true, replaced = true) else before
    }

    fun all(): Map<String, Entry>

    /** Durable when it returns true; false when it couldn't be stored. */
    fun put(key: String, entry: Entry): Boolean

    fun remove(key: String)
}

/** For tests and previews. */
class InMemoryPairJournal : PairJournal {
    private val map = ConcurrentHashMap<String, PairJournal.Entry>()

    override fun all(): Map<String, PairJournal.Entry> = map.toMap()

    override fun put(key: String, entry: PairJournal.Entry): Boolean {
        map[key] = entry
        return true
    }

    override fun remove(key: String) {
        map.remove(key)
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

    /** The phone couldn't write down that a Pair is on its way; nothing was sent, the code stays unused (qa-91 S3). */
    data object PhoneStorage : PairFailure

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
