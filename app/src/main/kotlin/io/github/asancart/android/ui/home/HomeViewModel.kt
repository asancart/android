package io.github.asancart.android.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.asancart.android.capture.ProfileSendState
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.profile.ActivationBlocker
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.BindingRepair
import io.github.asancart.android.core.profile.BindingRules
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileRepository
import io.github.asancart.android.core.profile.activationBlockers
import io.github.asancart.android.core.queue.Flush
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.template.StoredTemplate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * REQ-APP-029: one card per Profile, with its queue length and last send error (REQ-APP-014), time
 * since the last SMS and heartbeat, the test heartbeat (REQ-APP-028) and the revoked or credential
 * lost state (REQ-APP-030, REQ-APP-030a).
 */
class HomeViewModel(
    private val profiles: ProfileRepository,
    private val smsPermissionsGranted: () -> Boolean,
    private val queueSizes: StateFlow<Map<String, Int>> = MutableStateFlow(emptyMap()),
    private val sendStates: StateFlow<Map<String, ProfileSendState>> = MutableStateFlow(emptyMap()),
    /** Whether the Profile's credential is lost (REQ-APP-030a). */
    private val credentialLost: (String) -> Boolean = { false },
    /** One test heartbeat (REQ-APP-028); «دوباره امتحان کن» on a revoked Profile. */
    private val sendTest: suspend (String) -> Beat = { Beat.NotSent(Beat.Why.GONE) },
    /** The Parser Templates on the phone: a refresh can make a Card Binding wrong (REQ-APP-007). */
    private val templates: StateFlow<List<StoredTemplate>?> = MutableStateFlow(null),
    /** The target is told of a new heartbeat interval. */
    private val heartbeatChanged: suspend (String) -> Unit = {},
    /** The Profiles whose last answered report the target refused: the next one may go the same way. */
    private val refused: StateFlow<Set<String>> = MutableStateFlow(emptySet()),
) : ViewModel() {
    /** By Profile id, with the Device it was for: pairing again makes a new one, and the old result says nothing about it. */
    private val tests = MutableStateFlow<Map<String, Pair<String?, TestState>>>(emptyMap())

    /** Counts [refresh] calls. */
    private val looks = MutableStateFlow(0)

    val state: StateFlow<HomeUiState> = combine(profiles.profiles, queueSizes, sendStates, tests, combine(looks, templates, refused, ::Triple)) { p, q, s, t, _ -> toUiState(p, q, s, t) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), toUiState(profiles.profiles.value, queueSizes.value, sendStates.value, tests.value))

    /** Reads what no flow tells again: the SMS permissions and the credentials. For a screen that is back. */
    fun refresh() = looks.update { it + 1 }

    /** REQ-APP-027: turning on is refused while a blocker remains; turning off always works. */
    fun setEnabled(id: String, enabled: Boolean) {
        val profile = profiles.profiles.value.firstOrNull { it.id == id } ?: return
        if (enabled && profile.activationBlockers(smsPermissionsGranted(), profiles.profiles.value).isNotEmpty()) return
        profiles.setEnabled(id, enabled)
    }

    /**
     * REQ-APP-004: false when the phone couldn't store it. The target hears it at once. Off is told by one
     * last heartbeat with interval 0 (REQ-DEV-022), shown like a test: if it doesn't arrive, the target
     * goes on waiting for this Device and will call it silent.
     */
    fun setHeartbeat(id: String, setting: HeartbeatSetting): Boolean {
        val profile = try {
            profiles.update(id) { it.copy(heartbeat = setting) }
        } catch (_: Exception) {
            return false
        } ?: return false
        if (!profile.enabled || !profile.paired || profile.revoked || credentialLost(id)) return true
        if (setting.enabled) viewModelScope.launch { heartbeatChanged(id) } else test(id)
        return true
    }

    /** REQ-APP-028: sends one heartbeat now; never a Transfer Report. A second tap while it runs does nothing. */
    fun test(id: String) {
        if (tests.value[id]?.second == TestState.Busy) return
        val device = deviceOf(id)
        tests.value = tests.value + (id to (device to TestState.Busy))
        viewModelScope.launch {
            val result = when (val b = sendTest(id)) {
                is Beat.Sent -> TestState.Ok(b.at, b.latencyMs)
                is Beat.Failed -> TestState.Failed(b.error)
                is Beat.Revoked -> TestState.Failed(b.error)
                is Beat.NotSent -> TestState.NotSent(b.why)
            }
            tests.value = tests.value + (id to (device to result))
        }
    }

    private fun deviceOf(id: String): String? = profiles.profiles.value.firstOrNull { it.id == id }?.connection?.deviceId

    private fun toUiState(list: List<Profile>, queue: Map<String, Int>, sends: Map<String, ProfileSendState>, testStates: Map<String, Pair<String?, TestState>>): HomeUiState {
        val granted = smsPermissionsGranted()
        return HomeUiState(
            list.map { p ->
                val test = testStates[p.id]?.takeIf { (device, _) -> device == p.connection?.deviceId }?.second
                p.toCard(granted, list, templates.value, queue[p.id] ?: 0, sends[p.id] ?: ProfileSendState(), test, credentialLost(p.id), p.id in refused.value)
            },
        )
    }
}

data class HomeUiState(val profiles: List<ProfileCard>) {
    /** "All Profiles that are on work" only makes sense once one is on, and not while one of them has trouble (T4.41). */
    val showAllOk: Boolean get() = profiles.any { it.enabled } && profiles.none { it.enabled && it.inTrouble }
}

/** The test button's state on a card (REQ-APP-028). */
sealed interface TestState {
    data object Busy : TestState

    data class Ok(val at: Instant, val latencyMs: Long) : TestState

    data class Failed(val error: SendError) : TestState

    data class NotSent(val why: Beat.Why) : TestState
}

data class ProfileCard(
    val id: String,
    val name: String,
    val isPlatform: Boolean,
    val shopName: String?,
    val host: String,
    val enabled: Boolean,
    /** What keeps the switch from being turned on (REQ-APP-027). */
    val blockers: Set<ActivationBlocker>,
    val queueLength: Int,
    /** "Melli 4821" style labels of Cards with a Card Binding. */
    val boundCards: List<String>,
    val setupFinished: Boolean,
    val paired: Boolean = false,
    val revoked: Boolean = false,
    val credentialLost: Boolean = false,
    val lastSmsAt: Instant? = null,
    val lastSignalAt: Instant? = null,
    /** The queue's last send error while items wait (REQ-APP-014). */
    val queueError: SendError? = null,
    val test: TestState? = null,
    /** The last heartbeat's error; null once one got through, or when it is off. */
    val signalError: SendError? = null,
    /** Card Bindings to repair (REQ-APP-007). */
    val repairs: Map<CardBinding, BindingRepair> = emptyMap(),
    /** The Profile that is on and shares no card number (REQ-APP-006), with [ActivationBlocker.NO_SHARED_CARD]. */
    val conflictWith: String? = null,
    /** The target refused the last report it answered. */
    val lastRefused: Boolean = false,
) {
    val canTurnOn: Boolean get() = blockers.isEmpty()

    /** It can't capture or send as it should: a failed queue or heartbeat, a revoked or lost credential, a missing permission, a Binding to repair, a refused report. */
    val inTrouble: Boolean get() = revoked || credentialLost || queueError != null || signalError != null || blockers.isNotEmpty() || repairs.isNotEmpty() || lastRefused
}

private fun Profile.toCard(smsPermissionsGranted: Boolean, all: List<Profile>, templates: List<StoredTemplate>?, queueLength: Int, send: ProfileSendState, test: TestState?, lost: Boolean, refused: Boolean): ProfileCard {
    val connection = connection
    val boundKeys = cardBindings.flatMap { it.cardKeys }.toSet()
    val cards = connection?.cards.orEmpty()
    return ProfileCard(
        id = id,
        name = name,
        isPlatform = target.kind == ApiTarget.Kind.PLATFORM,
        shopName = connection?.shop?.name,
        host = target.host,
        enabled = enabled,
        blockers = activationBlockers(smsPermissionsGranted, all),
        queueLength = queueLength,
        boundCards = cards.filter { it.cardKey in boundKeys }.map { it.maskedNumber.takeLast(4) },
        // REQ-APP-024: every paired Card has a Card Binding, SMS can be read, and the Profile was turned on or tested once.
        setupFinished = connection != null && cards.isNotEmpty() && cards.all { it.cardKey in boundKeys } && smsPermissionsGranted &&
            (enabled || send.heartbeat.lastSentAt != null),
        paired = paired,
        revoked = revoked,
        credentialLost = lost,
        lastSmsAt = send.lastSmsAt,
        lastSignalAt = send.heartbeat.lastSentAt,
        queueError = send.queue.lastError?.takeIf { queueLength > 0 && send.queue.stopped != Flush.Stop.REVOKED },
        test = test,
        signalError = send.heartbeat.error?.takeIf { heartbeat.enabled },
        repairs = BindingRules.repairs(this, templates),
        conflictWith = BindingRules.conflict(this, all.filter { it.enabled })?.name,
        lastRefused = refused,
    )
}
