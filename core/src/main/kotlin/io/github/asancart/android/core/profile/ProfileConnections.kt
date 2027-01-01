package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CardsResponse
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.DeviceCredential
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.PairRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * A Profile's link to its API target (T4.3): Pair (REQ-DEV-001, REQ-APP-023) with the Platform or a
 * custom target, the Cards refresh (REQ-DEV-008, REQ-APP-040), the revoked state a `401` sets
 * (REQ-APP-030) and Profile removal with Unpair (REQ-DEV-009, REQ-APP-040). The Device credential
 * goes only to [credentials]; it is never logged, nor is the pairing code ([events] gets ids, codes
 * and counts, REQ-OPS-011).
 *
 * A paired Profile whose credential is gone from the phone (the Keystore key lost, app data cleared)
 * or isn't a [DeviceCredential] has its **credential lost** ([credentialLost]): no call is made for it,
 * and it is not revoked, since its target refused nothing. It has to be paired again, and removing it
 * can't call Unpair, so its Device may still be listed (T4.3 QA, qa-40 (d)).
 *
 * A credential store that can't be used right now (the Keystore out of service, T4.34) loses nothing:
 * the call answers [ErrorCode.CREDENTIAL_STORE_UNAVAILABLE] or [ApiResult.Unreachable] with
 * [STORE_UNAVAILABLE], to be tried again, and the Profile is neither revoked nor credential lost.
 *
 * No call here throws for a target's answer, a bad credential, a failing credential store or a
 * Profile removed meanwhile (qa-40 (b), T4.34). Store and file work runs on [io], not on the caller's
 * dispatcher (T4.28).
 *
 * Pairing, removal and the end of a Cards refresh take turns, so a Profile can't be removed while it
 * is being paired, and a refresh answer for an earlier pairing never changes a newer one (T4.28).
 */
class ProfileConnections(
    private val profiles: ProfileRepository,
    private val credentials: CredentialStore,
    /** The Device API of a target, with a credential or none (Pair). */
    private val apiFor: (target: ApiTarget, credential: String?) -> DeviceApi,
    /** Sent as `app_version` (REQ-DEV-001). */
    private val appVersion: String,
    /** REQ-APP-021: the name of the default Profile made when the last one is removed. */
    private val defaultProfileName: () -> String,
    /** The rest of a removed Profile on the phone: its queue, unparsed SMS and settings (REQ-APP-030). */
    private val onRemoved: (profileId: String) -> Unit = {},
    /**
     * An unpaired Profile is about to get another target: whatever was allowed for the old address only
     * (the crash report opt-in, REQ-OPS-013) must not go on for a credential of the new one.
     */
    private val onTargetChanging: (profileId: String) -> Unit = {},
    private val events: EventSink = EventSink { _, _ -> },
    private val clock: () -> Instant = Instant::now,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The target answered Cards for the pairing with this Shop; [CardsResponse.resendAcceptedFrom] is the sending's to do. */
    private val onCards: (profileId: String, shopId: String, resendFrom: Instant?) -> Unit = { _, _, _ -> },
) {
    private val mutex = Mutex()

    /** The Device API of [profile] with its credential; null credential before pairing or while it can't be read. */
    fun api(profile: Profile): DeviceApi = apiFor(profile.target, read(profile).let { (it as? CredentialRead.Present)?.value })

    /**
     * Profile setup's first step (REQ-APP-022): the [name] and [target] of a new Profile ([profileId]
     * null) or of one not paired yet. A paired Profile keeps its target, since its credential belongs to
     * it; only its name changes. The Profile, or null when it is gone. A new target takes a turn, so it
     * never changes under a running Pair; a new name waits for nothing (qa-91 S6). Throws when the phone
     * can't store it.
     */
    suspend fun setUp(profileId: String?, name: String, target: ApiTarget): Profile? {
        val before = profileId?.let(::findOrNull)
        if (before != null && (before.paired || before.target == target)) {
            return withContext(io) { profiles.update(profileId) { it.copy(name = name) } }
        }
        return locked {
            if (profileId == null) {
                return@locked profiles.add(name, target).also { events.event("profile_added", "profile_id" to it.id, "target" to target.kind.name) }
            }
            val now = findOrNull(profileId) ?: return@locked null
            if (!now.paired && now.target != target) {
                onTargetChanging(profileId)
                // Of a Pair cut short by the end of the process (qa-91 S4).
                delete(profileId)
            }
            profiles.update(profileId) { if (it.paired) it.copy(name = name) else it.copy(name = name, target = target) }
        }
    }

    /**
     * Pairs [profileId] with its target using the one-time [pairingCode] (REQ-DEV-001). On success the
     * credential is stored, the Profile gets its Shop, Cards and Banks, and a revoked Profile is no
     * longer revoked: pairing again with the same Shop keeps its Card Bindings (REQ-APP-030). Those of
     * another Shop name Cards the new one doesn't have, and would report each deposit to the wrong one:
     * they go, and the Profile is off until it has one again (REQ-APP-027). On any failure the Profile is
     * left as it was.
     *
     * No Pair is sent while the credential store can't save ([ErrorCode.CREDENTIAL_STORE_UNAVAILABLE],
     * status [ApiResult.Error.NO_REQUEST]). When storing still fails after the target paired, the new
     * credential unpairs that Device at once: [ErrorCode.CREDENTIAL_STORE_UNAVAILABLE] when that worked,
     * [ErrorCode.CREDENTIAL_NOT_STORED] when the Device may stay listed (both status `201`; T4.34). The
     * same when the phone can't write the paired Profile down (its storage full, T4.22).
     */
    suspend fun pair(profileId: String, pairingCode: String, deviceName: String): ApiResult<Profile> = locked {
        val profile = findOrNull(profileId) ?: return@locked notFound<Profile>("pair_failed", profileId)
        if (!writable()) {
            events.event("pair_failed", "profile_id" to profileId, "target" to profile.target.kind.name, "reason" to STORE_UNAVAILABLE)
            return@locked ApiResult.Error(ApiResult.Error.NO_REQUEST, ErrorCode.CREDENTIAL_STORE_UNAVAILABLE, "")
        }
        when (val r = apiFor(profile.target, null).pair(PairRequest(pairingCode, deviceName, appVersion))) {
            is ApiResult.Ok -> {
                val paired = r.value
                if (!DeviceCredential.isValid(paired.deviceCredential)) {
                    // REQ-DEV-030: it couldn't go in the Authorization header, so nothing is stored (qa-40 (b)).
                    events.event("pair_failed", "profile_id" to profileId, "target" to profile.target.kind.name, "code" to ErrorCode.INVALID_RESPONSE)
                    return@locked ApiResult.Error(PAIR_CREATED, ErrorCode.INVALID_RESPONSE, "")
                }
                if (!put(profile, paired.deviceId, paired.deviceCredential)) return@locked undoPair(profile, paired.deviceCredential)
                val connection = Connection(paired.deviceId, deviceName, paired.shop, paired.cards, paired.banks)
                val updated = try {
                    profiles.update(profileId) { it.pairedWith(connection) }
                } catch (e: Exception) {
                    // Storage full (T4.22). A Pair needs a Profile without a working credential, so none is lost here.
                    events.event("profile_not_stored", "profile_id" to profileId, "reason" to e.javaClass.simpleName)
                    delete(profileId)
                    return@locked undoPair(profile, paired.deviceCredential)
                } ?: return@locked notFound<Profile>("pair_failed", profileId).also { delete(profileId) }
                events.event("pair_ok", "profile_id" to profileId, "target" to profile.target.kind.name, "device_id" to paired.deviceId, "cards" to paired.cards.size)
                ApiResult.Ok(updated)
            }
            is ApiResult.Error -> {
                events.event("pair_failed", "profile_id" to profileId, "target" to profile.target.kind.name, "http" to r.httpStatus, "code" to r.code, "request_id" to r.requestId)
                r
            }
            is ApiResult.Unreachable -> {
                events.event("pair_failed", "profile_id" to profileId, "target" to profile.target.kind.name, "reason" to "unreachable")
                r
            }
            // Pair takes no credential; only a DeviceApi that wrongly asks for one gets here.
            ApiResult.NoCredential -> {
                events.event("pair_failed", "profile_id" to profileId, "target" to profile.target.kind.name, "reason" to "no_credential")
                ApiResult.NoCredential
            }
        }
    }

    private fun Profile.pairedWith(new: Connection): Profile {
        val before = connection
        if (before == null || before.shop.id == new.shop.id) return copy(connection = new)
        val here = new.cards.map { it.cardKey }.toSet()
        val left = cardBindings.mapNotNull { b -> b.cardKeys.filter { it in here }.ifEmpty { null }?.let { b.copy(cardKeys = it) } }
        events.event("paired_with_another_shop", "profile_id" to id, "bindings_dropped" to cardBindings.size - left.size)
        val on = enabled && left.isNotEmpty()
        // One that stays on reads for the new Shop from now on: an SMS from before, also one the inbox still has, was the first one's.
        return copy(connection = new, cardBindings = left, enabled = on, enabledAt = if (on) clock() else null)
    }

    /**
     * Unpair for [profile]'s present pairing, to be called once a new Pair has replaced it; null when it
     * isn't revoked or has no usable credential. After a `401` that was the target's own fault its Device
     * is still active, and nothing on the phone could unpair it any more (qa-91). The answer changes nothing.
     */
    fun oldPairing(profile: Profile): (suspend () -> Unit)? {
        if (!profile.revoked) return null
        val credential = (read(profile) as? CredentialRead.Present)?.value?.takeIf(DeviceCredential::isValid) ?: return null
        return {
            val r = withContext(io) { unpair(profile.target, credential) }
            events.event("old_pairing_unpaired", "profile_id" to profile.id, "done" to (r is ApiResult.Ok), "http" to (r as? ApiResult.Error)?.httpStatus)
        }
    }

    /** The target paired but the credential couldn't be stored: Unpair with it, so no Device is left listed for nothing. */
    private suspend fun undoPair(profile: Profile, credential: String): ApiResult<Profile> {
        val undone = when (val u = unpair(profile.target, credential)) {
            is ApiResult.Ok -> true
            is ApiResult.Error -> u.unauthorized
            else -> false
        }
        events.event("pair_failed", "profile_id" to profile.id, "target" to profile.target.kind.name, "reason" to STORE_UNAVAILABLE, "device_still_listed" to !undone)
        return ApiResult.Error(PAIR_CREATED, if (undone) ErrorCode.CREDENTIAL_STORE_UNAVAILABLE else ErrorCode.CREDENTIAL_NOT_STORED, "")
    }

    /**
     * True when [profileId] is paired and not revoked but the phone holds no usable credential for it:
     * nothing can be sent until it is paired again (see the class comment). False for a credential that
     * can't be read right now (T4.34) and for a Profile that is gone.
     */
    fun credentialLost(profileId: String): Boolean {
        val p = findOrNull(profileId) ?: return false
        if (!p.paired || p.revoked) return false
        return when (val c = read(p)) {
            is CredentialRead.Present -> !DeviceCredential.isValid(c.value)
            CredentialRead.None -> true
            CredentialRead.Unavailable -> false
        }
    }

    /**
     * REQ-DEV-008: the Profile's Cards and Banks as the target has them now, on app start and from the
     * Profile screen (REQ-APP-040). A Profile not paired, or revoked, is returned as it is, with no call.
     * A `401` marks it revoked (REQ-APP-030). A Profile whose credential is lost makes no call and is
     * [ApiResult.NoCredential]; it is not revoked (qa-40 (d)). A credential store out of service is
     * [ApiResult.Unreachable] ([STORE_UNAVAILABLE]); a Profile that is gone is
     * [ErrorCode.PROFILE_NOT_FOUND] (T4.34).
     *
     * The answer counts only for the pairing it was asked with: when the Profile was paired again or
     * removed while the call ran, it is left as it is now (T4.28: a late `401` for the old credential
     * never marks the new pairing revoked).
     */
    suspend fun refreshCards(profileId: String): ApiResult<Profile> = withContext(io) {
        val profile = findOrNull(profileId) ?: return@withContext notFound<Profile>("cards_refresh_failed", profileId)
        if (!profile.paired || profile.revoked) return@withContext ApiResult.Ok(profile)
        val credential = when (val c = read(profile)) {
            is CredentialRead.Present -> c.value.takeIf(DeviceCredential::isValid)
            CredentialRead.None -> null
            CredentialRead.Unavailable -> {
                events.event("cards_refresh_failed", "profile_id" to profileId, "reason" to STORE_UNAVAILABLE)
                return@withContext ApiResult.Unreachable(STORE_UNAVAILABLE)
            }
        }
        val r = if (credential != null) apiFor(profile.target, credential).cards() else ApiResult.NoCredential
        mutex.withLock {
            val now = findOrNull(profileId) ?: return@withLock notFound<Profile>("cards_refresh_failed", profileId)
            if (credential != null && !samePairing(now, profile, credential)) {
                events.event("cards_refresh_stale", "profile_id" to profileId)
                return@withLock ApiResult.Ok(now)
            }
            when (r) {
                is ApiResult.Ok -> {
                    val updated = profiles.update(profileId) { p ->
                        p.copy(connection = p.connection?.refreshed(r.value, p.cardBindings))
                    } ?: now
                    events.event("cards_refreshed", "profile_id" to profileId, "cards" to r.value.cards.size)
                    updated.connection?.let { onCards(profileId, it.shop.id, r.value.resendAcceptedFrom) }
                    ApiResult.Ok(updated)
                }
                is ApiResult.Error -> {
                    events.event("cards_refresh_failed", "profile_id" to profileId, "http" to r.httpStatus, "code" to r.code, "request_id" to r.requestId)
                    if (r.unauthorized) markRevoked(profileId)
                    r
                }
                is ApiResult.Unreachable -> {
                    events.event("cards_refresh_failed", "profile_id" to profileId, "reason" to "unreachable")
                    r
                }
                ApiResult.NoCredential -> {
                    events.event("cards_refresh_failed", "profile_id" to profileId, "reason" to "credential_lost")
                    ApiResult.NoCredential
                }
            }
        }
    }

    /** The answer's Cards and Banks, and what is still needed of Cards it left out ([Connection.absentCards]). */
    private fun Connection.refreshed(r: CardsResponse, bindings: List<CardBinding>): Connection {
        val sent = r.cards.map { it.cardKey }.toSet()
        val bound = bindings.flatMap { it.cardKeys }.toSet()
        val absent = (cards + absentCards).distinctBy { it.cardKey }.filter { it.cardKey in bound && it.cardKey !in sent }
        val sentBanks = r.banks.map { it.id }.toSet()
        val absentBanks = absent.map { it.bankId }.toSet() - sentBanks
        return copy(cards = r.cards, banks = r.banks + banks.filter { it.id in absentBanks }, absentCards = absent)
    }

    /** [now] is still the pairing [before] was when its call went out with [credential]. */
    private fun samePairing(now: Profile, before: Profile, credential: String): Boolean =
        now.connection?.deviceId == before.connection?.deviceId && !now.revoked && read(now) == CredentialRead.Present(credential)

    /**
     * App start (REQ-APP-040): every paired Profile that isn't revoked. One Profile's failure, even an
     * unexpected exception, never stops the others (qa-40 (b)); only its class name is logged, as its
     * message could quote what the target sent.
     */
    suspend fun refreshAllCards() {
        for (p in profiles.profiles.value) {
            if (!p.paired || p.revoked) continue
            try {
                refreshCards(p.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                events.event("cards_refresh_failed", "profile_id" to p.id, "reason" to e.javaClass.simpleName)
            }
        }
    }

    /**
     * REQ-APP-030: a `401` on any authenticated call marks the Profile revoked. True when this call
     * marked it (the first `401`), so the caller notifies once.
     */
    fun markRevoked(profileId: String): Boolean {
        var marked = false
        profiles.update(profileId) { p ->
            val c = p.connection
            if (c == null || c.revokedAt != null) p else p.copy(connection = c.copy(revokedAt = clock())).also { marked = true }
        }
        if (marked) events.event("profile_revoked", "profile_id" to profileId)
        return marked
    }

    /**
     * What Transfer Reports and heartbeats (T4.4) may use for [profileId]: its Device API with its
     * credential and the pairing it belongs to, or why there is none. They don't take the Pair/removal
     * turn (REQ-APP-030 "Turns"). A revoked Profile still gets its API, [SendAccess.Ready.revoked] set:
     * only «دوباره امتحان کن» (one heartbeat) calls it then (REQ-APP-030).
     */
    fun sendAccess(profileId: String): SendAccess {
        val p = findOrNull(profileId) ?: return SendAccess.Gone
        val c = p.connection ?: return SendAccess.NotPaired
        return when (val r = read(p)) {
            is CredentialRead.Present ->
                if (DeviceCredential.isValid(r.value)) SendAccess.Ready(apiFor(p.target, r.value), c.deviceId, c.revokedAt != null, c.shop.id)
                else if (c.revokedAt != null) SendAccess.Revoked else SendAccess.CredentialLost
            CredentialRead.None -> if (c.revokedAt != null) SendAccess.Revoked else SendAccess.CredentialLost
            CredentialRead.Unavailable -> SendAccess.StoreUnavailable
        }
    }

    /**
     * REQ-APP-030 for a call made with the pairing [deviceId]: a `401` marks the Profile revoked only
     * while that pairing is still the Profile's (a late `401` for an old credential never revokes a new
     * pairing, T4.28). True when this call marked it.
     */
    fun markRevokedFor(profileId: String, deviceId: String): Boolean {
        var marked = false
        profiles.update(profileId) { p ->
            val c = p.connection
            if (c == null || c.revokedAt != null || c.deviceId != deviceId) p else p.copy(connection = c.copy(revokedAt = clock())).also { marked = true }
        }
        if (marked) events.event("profile_revoked", "profile_id" to profileId)
        return marked
    }

    /**
     * REQ-APP-030 «دوباره امتحان کن»: a heartbeat with the pairing [deviceId] succeeded, so the target
     * takes the credential again (a `401` sent by a server fault) and the revoked state goes. True when
     * it was revoked.
     */
    fun clearRevoked(profileId: String, deviceId: String): Boolean {
        var cleared = false
        profiles.update(profileId) { p ->
            val c = p.connection
            if (c == null || c.revokedAt == null || c.deviceId != deviceId) p else p.copy(connection = c.copy(revokedAt = null)).also { cleared = true }
        }
        if (cleared) events.event("profile_unrevoked", "profile_id" to profileId)
        return cleared
    }

    /**
     * Removes a Profile (REQ-APP-040). A paired Profile that isn't revoked calls Unpair first
     * (REQ-DEV-009); a revoked one skips it. A `401` to Unpair means the target already refuses the
     * credential, so it counts as done. When Unpair fails otherwise, the Device stays listed in the
     * dashboard until the Shop revokes it: with [evenIfUnpairFails] false the Profile is kept and
     * [Removal.UnpairFailed] says why, so the user can try again or remove it anyway. A credential store
     * out of service is such a failure ([ApiResult.Unreachable] with [STORE_UNAVAILABLE], T4.34).
     *
     * A Profile whose credential is lost can't call Unpair at all: with [evenIfUnpairFails] false it is
     * kept and [Removal.CredentialLost] says so, so the app can tell the user that the Device may still
     * be listed and is removed in the dashboard (qa-40 (d)). Removed anyway, it is
     * `Removed(deviceStillListed = true)`. A Profile can always be removed this way, whatever its
     * credential, its credential store or its target answers (qa-40 (b), T4.34).
     *
     * Removal deletes the credential and, through [onRemoved], the Profile's queue and other data. The
     * last Profile is replaced by a new default one (REQ-APP-021). A Profile already gone (removed by an
     * earlier call, a double tap) is [Removal.AlreadyRemoved].
     */
    suspend fun remove(profileId: String, evenIfUnpairFails: Boolean): Removal = locked {
        val profile = findOrNull(profileId) ?: return@locked Removal.AlreadyRemoved
        var stillListed = false
        if (profile.paired && !profile.revoked) {
            val r: ApiResult<Unit> = when (val c = read(profile)) {
                is CredentialRead.Present -> if (DeviceCredential.isValid(c.value)) unpair(profile.target, c.value) else ApiResult.NoCredential
                CredentialRead.None -> ApiResult.NoCredential
                CredentialRead.Unavailable -> ApiResult.Unreachable(STORE_UNAVAILABLE)
            }
            when (r) {
                is ApiResult.Ok -> events.event("unpair_ok", "profile_id" to profileId)
                is ApiResult.Error -> events.event("unpair_failed", "profile_id" to profileId, "http" to r.httpStatus, "code" to r.code, "request_id" to r.requestId)
                is ApiResult.Unreachable -> events.event("unpair_failed", "profile_id" to profileId, "reason" to if (r.reason == STORE_UNAVAILABLE) STORE_UNAVAILABLE else "unreachable")
                ApiResult.NoCredential -> events.event("unpair_failed", "profile_id" to profileId, "reason" to "credential_lost")
            }
            val unpaired = r is ApiResult.Ok || (r is ApiResult.Error && r.unauthorized)
            if (!unpaired) {
                if (!evenIfUnpairFails) return@locked if (r == ApiResult.NoCredential) Removal.CredentialLost else Removal.UnpairFailed(r)
                stillListed = true
            }
        }
        profiles.remove(profileId)
        delete(profileId)
        onRemoved(profileId)
        events.event("profile_removed", "profile_id" to profileId, "device_still_listed" to stillListed)
        if (profiles.profiles.value.isEmpty()) profiles.ensureDefaultProfile(defaultProfileName())
        Removal.Removed(deviceStillListed = stillListed)
    }

    /** Unpair that never throws: an unexpected exception is a failed Unpair, by its class name only. */
    private suspend fun unpair(target: ApiTarget, credential: String?): ApiResult<Unit> = try {
        apiFor(target, credential).unpair()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.Unreachable(e.javaClass.simpleName)
    }

    /**
     * Drops credentials no paired Profile owns: of a removal or a Pair cut short by the end of the
     * process (qa-91 S4). Takes a turn, as a running Pair stores the credential before the Profile.
     */
    suspend fun dropOrphanCredentials() = locked {
        guarded(Unit) { credentials.retainOnly(profiles.profiles.value.filter { it.paired }.map { it.id }.toSet()) }
    }

    /** Pair and removal take turns, on [io]. */
    private suspend fun <T> locked(block: suspend () -> T): T = withContext(io) { mutex.withLock { block() } }

    private fun findOrNull(profileId: String): Profile? = profiles.profiles.value.firstOrNull { it.id == profileId }

    private fun <T> notFound(event: String, profileId: String): ApiResult<T> {
        events.event(event, "profile_id" to profileId, "code" to ErrorCode.PROFILE_NOT_FOUND)
        return ApiResult.Error(ApiResult.Error.NO_REQUEST, ErrorCode.PROFILE_NOT_FOUND, "")
    }

    // The store is not to throw (CredentialStore); these hold even when one does (T4.34).
    /** The credential of [profile]'s own pairing with its own target; one of any other is none. */
    private fun read(profile: Profile): CredentialRead {
        val deviceId = profile.connection?.deviceId ?: return CredentialRead.None
        return guarded(CredentialRead.Unavailable) { credentials.read(profile.id, profile.target.baseUrl, deviceId) }
    }

    private fun put(profile: Profile, deviceId: String, credential: String): Boolean =
        guarded(false) { credentials.put(profile.id, profile.target.baseUrl, deviceId, credential) }

    private fun writable(): Boolean = guarded(false) { credentials.writable() }

    private fun delete(profileId: String) = guarded(Unit) { credentials.delete(profileId) }

    private inline fun <T> guarded(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        events.event("credential_store_failed", "reason" to e.javaClass.simpleName)
        fallback
    }

    companion object {
        /** [ApiResult.Unreachable.reason] when the credential store can't be used right now (T4.34). */
        const val STORE_UNAVAILABLE = "credential_store_unavailable"

        /** REQ-DEV-001's success status, for a `201` whose credential is refused or can't be stored. */
        private const val PAIR_CREATED = 201
    }
}

/** What [ProfileConnections.sendAccess] found for Transfer Reports and heartbeats (T4.4). */
sealed interface SendAccess {
    /** Calls go to [api], with the credential of the pairing [deviceId]; [revoked]: a `401` revoked it (REQ-APP-030). */
    class Ready(val api: DeviceApi, val deviceId: String, val revoked: Boolean, val shopId: String? = null) : SendAccess {
        override fun toString(): String = "Ready(deviceId=$deviceId, revoked=$revoked)"
    }

    /** Revoked, and no usable credential left on the phone either: only pairing again helps. */
    data object Revoked : SendAccess

    /** REQ-APP-030a: paired, not revoked, no usable credential. No call, no retry. */
    data object CredentialLost : SendAccess

    /** The credential store can't be read right now (T4.34): retried as for an unreachable target. */
    data object StoreUnavailable : SendAccess

    /** Not paired yet: nothing to send to. */
    data object NotPaired : SendAccess

    /** The Profile was removed. */
    data object Gone : SendAccess
}

/** The outcome of [ProfileConnections.remove]. */
sealed interface Removal {
    /**
     * The Profile is gone. [deviceStillListed]: Unpair failed or couldn't be called, so the Device may
     * stay listed in the dashboard until the Shop removes it there (REQ-APP-040); the app tells the user.
     */
    data class Removed(val deviceStillListed: Boolean) : Removal

    /** Unpair failed and the Profile was kept ([ProfileConnections.remove] with `evenIfUnpairFails = false`). */
    data class UnpairFailed(val failure: ApiResult<Unit>) : Removal

    /** The Profile was already gone (an earlier removal, a double tap): nothing was done (T4.34). */
    data object AlreadyRemoved : Removal

    /**
     * The Profile's credential is lost, so Unpair can't be called, and the Profile was kept
     * ([ProfileConnections.remove] with `evenIfUnpairFails = false`). Trying again can't help: the app
     * tells the user the Device may still be listed and to remove it in the dashboard, then removes the
     * Profile anyway (qa-40 (d)).
     */
    data object CredentialLost : Removal
}

/** Log events with ids, codes and counts only (REQ-OPS-011): never a credential, pairing code or SMS data. */
fun interface EventSink {
    fun event(name: String, vararg fields: Pair<String, Any?>)
}
