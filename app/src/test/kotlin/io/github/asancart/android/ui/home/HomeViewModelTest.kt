package io.github.asancart.android.ui.home

import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.heartbeat.HeartbeatSetting
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.Card
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.InMemoryProfileRepository
import androidx.lifecycle.viewModelScope
import io.github.asancart.android.capture.ProfileSendState
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.heartbeat.Beat
import io.github.asancart.android.core.heartbeat.HeartbeatStatus
import io.github.asancart.android.core.queue.QueueStatus
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.template.StoredTemplate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val repo = InMemoryProfileRepository(ApiTarget.platform("http://10.0.2.2:8080"), newId = { "p1" }).apply { ensureDefaultProfile("پروفایل اصلی") }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun defaultProfileIsShownOffUnpairedAndBlocked() {
        val card = HomeViewModel(repo, { false }).state.value.profiles.single()
        assertEquals("پروفایل اصلی", card.name)
        assertTrue(card.isPlatform)
        assertEquals("10.0.2.2:8080", card.host)
        assertEquals(null, card.shopName)
        assertFalse(card.enabled)
        assertFalse(card.canTurnOn)
        assertFalse(card.setupFinished)
    }

    @Test
    fun turningOnIsRefusedWhileBlocked() {
        val vm = HomeViewModel(repo, { true })
        vm.setEnabled("p1", true)
        assertFalse(repo.profiles.value.single().enabled)
    }

    @Test
    fun theTestButtonShowsTheTimeAndLatencyOrTheExactError() {
        val at = Instant.parse("2026-12-15T08:00:00Z")
        var answer: Beat = Beat.Sent(at, 87)
        val vm = HomeViewModel(repo, { false }, sendTest = { answer })
        val seen = mutableListOf<HomeUiState>()
        vm.viewModelScope.launch { vm.state.collect { seen += it } }
        vm.test("p1")
        assertEquals(TestState.Ok(at, 87), vm.state.value.profiles.single().test)
        answer = Beat.Failed(SendError.Unreachable("ConnectException"))
        vm.test("p1")
        assertEquals(TestState.Failed(SendError.Unreachable("ConnectException")), vm.state.value.profiles.single().test)
    }

    @Test
    fun theCardShowsLastSmsLastSignalAndTheQueueErrorWhileItemsWait() {
        val at = Instant.parse("2026-12-15T08:00:00Z")
        val err = SendError.Answer(503, ErrorCode.HTTP_ERROR, "")
        val sends = MutableStateFlow(mapOf("p1" to ProfileSendState(queue = QueueStatus(2, null, err), lastSmsAt = at, heartbeat = HeartbeatStatus(lastSentAt = at.plusSeconds(5)))))
        val queue = MutableStateFlow(mapOf("p1" to 3))
        val vm = HomeViewModel(repo, { false }, queue, sends)
        vm.viewModelScope.launch { vm.state.collect { } }
        val card = vm.state.value.profiles.single()
        assertEquals(3, card.queueLength)
        assertEquals(at, card.lastSmsAt)
        assertEquals(at.plusSeconds(5), card.lastSignalAt)
        assertEquals(err, card.queueError)
        queue.value = mapOf("p1" to 0)
        assertEquals(null, vm.state.value.profiles.single().queueError)
    }

    private fun pair(device: String = "d1") = repo.update("p1") {
        it.copy(connection = Connection(device, "n", ShopRef("s", "s"), listOf(Card("c", "ck", "6037********4821", "melli")), emptyList()))
    }

    /** T4.41, REQ-APP-029: "all Profiles that are on work" is said only when it is so. */
    @Test
    fun allOkIsHiddenWhileAProfileThatIsOnCantWork() {
        pair()
        repo.update("p1") { it.copy(cardBindings = listOf(CardBinding("700717", "t", listOf("ck"))), enabled = true) }
        val sends = MutableStateFlow(emptyMap<String, ProfileSendState>())
        val queue = MutableStateFlow(mapOf("p1" to 1))
        var granted = true
        val refused = MutableStateFlow(emptySet<String>())
        val templates = MutableStateFlow<List<StoredTemplate>?>(null)
        val vm = HomeViewModel(repo, { granted }, queue, sends, templates = templates, refused = refused)
        vm.viewModelScope.launch { vm.state.collect { } }
        assertTrue(vm.state.value.showAllOk)
        val err = SendError.Answer(503, ErrorCode.HTTP_ERROR, "")
        sends.value = mapOf("p1" to ProfileSendState(queue = QueueStatus(1, null, err)))
        assertFalse(vm.state.value.showAllOk)
        sends.value = mapOf("p1" to ProfileSendState(heartbeat = HeartbeatStatus(failures = 1, error = err)))
        assertFalse(vm.state.value.showAllOk)
        // The heartbeat turned off: its old error says nothing about now.
        repo.update("p1") { it.copy(heartbeat = HeartbeatSetting(false, 300)) }
        assertTrue(vm.state.value.showAllOk)
        // The SMS permission taken away in the system settings: it sees no deposit any more.
        granted = false
        vm.refresh()
        assertFalse(vm.state.value.showAllOk)
        granted = true
        vm.refresh()
        assertTrue(vm.state.value.showAllOk)
        // The last report was refused: the next deposit may go the same way.
        refused.value = setOf("p1")
        assertFalse(vm.state.value.showAllOk)
        refused.value = setOf("other")
        assertTrue(vm.state.value.showAllOk)
        // The Binding's template isn't on the phone.
        templates.value = emptyList()
        assertFalse(vm.state.value.showAllOk)
        templates.value = null
        assertTrue(vm.state.value.showAllOk)
        // A Card left the Shop: its Binding needs repair.
        repo.update("p1") { it.copy(connection = it.connection!!.copy(cards = emptyList())) }
        assertFalse(vm.state.value.showAllOk)
        // Off: not one of those that are on.
        vm.setEnabled("p1", false)
        assertFalse(vm.state.value.showAllOk)
    }

    @Test
    fun anOldTestSignalIsGoneAfterPairingAgain() {
        pair()
        val at = Instant.parse("2026-12-15T08:00:00Z")
        val vm = HomeViewModel(repo, { true }, sendTest = { Beat.Sent(at, 87) })
        vm.viewModelScope.launch { vm.state.collect { } }
        vm.test("p1")
        assertEquals(TestState.Ok(at, 87), vm.state.value.profiles.single().test)
        pair("d2")
        assertEquals(null, vm.state.value.profiles.single().test)
    }

    /** T4.47: the target hears of a change at once, off included (REQ-DEV-022). */
    @Test
    fun theHeartbeatSettingIsStoredAndTold() {
        pair()
        val told = mutableListOf<String>()
        val vm = HomeViewModel(repo, { true }, sendTest = { told += "test"; Beat.Sent(Instant.EPOCH, 1) }, heartbeatChanged = { told += "changed" })
        // The Profile is off: nothing is sent, and it is told when it is turned on.
        assertTrue(vm.setHeartbeat("p1", HeartbeatSetting(true, 900)))
        assertTrue(told.isEmpty())
        repo.update("p1") { it.copy(enabled = true) }
        assertTrue(vm.setHeartbeat("p1", HeartbeatSetting(true, 3600)))
        assertTrue(vm.setHeartbeat("p1", HeartbeatSetting(false, 3600)))
        assertEquals(listOf("changed", "test"), told)
        assertEquals(HeartbeatSetting(false, 3600), repo.profiles.value.single().heartbeat)
        assertFalse(vm.setHeartbeat("gone", HeartbeatSetting(true, 900)))
    }
}
