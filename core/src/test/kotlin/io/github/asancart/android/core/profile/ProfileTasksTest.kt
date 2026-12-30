package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CardsResponse
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.PairRequest
import io.github.asancart.android.core.deviceapi.PairResponse
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T4.22: Pair, refresh and removal as the Profile screens use them; a lost answer and a process that ends. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTasksTest {
    private val platform = ApiTarget.platform("https://api.example.test")
    private val custom = ApiTarget.custom(TargetUrl.Valid("https://pay.example.com"))
    private val now = Instant.parse("2026-12-30T08:00:00Z")

    private var ids = 0
    private var failWrites = false
    private val repo = object : ListProfileRepository(platform, { "p${++ids}" }, emptyList()) {
        override fun persist(profiles: List<Profile>) {
            if (failWrites) throw IOException("no space left")
        }
    }
    private val credentials = InMemoryCredentialStore()
    private val journal = InMemoryPairJournal()
    private val events = mutableListOf<String>()
    private val targetChanges = mutableListOf<String>()

    private val codes = mutableListOf<String>()
    private var devices = 0
    private var gate: CompletableDeferred<Unit>? = null
    private var pairAnswer: () -> ApiResult<PairResponse> = {
        ApiResult.Ok(PairResponse("dev-${++devices}", "dvc_$devices", StubDeviceApi.SAMPLE_SHOP, StubDeviceApi.SAMPLE_CARDS, StubDeviceApi.SAMPLE_BANKS))
    }
    private var unpairAnswer: ApiResult<Unit> = ApiResult.Ok(Unit)
    private var cardsAnswer: ApiResult<CardsResponse> = ApiResult.Ok(CardsResponse(emptyList(), emptyList()))
    private var unpairs = 0

    private val api = object : DeviceApi by StubDeviceApi() {
        override suspend fun pair(request: PairRequest): ApiResult<PairResponse> {
            codes += request.pairingCode
            gate?.await()
            return pairAnswer()
        }

        override suspend fun unpair(): ApiResult<Unit> {
            unpairs++
            gate?.await()
            return unpairAnswer
        }

        override suspend fun cards(): ApiResult<CardsResponse> = cardsAnswer
    }

    private fun TestScope.connections() = ProfileConnections(
        profiles = repo,
        credentials = credentials,
        apiFor = { _, _ -> api },
        appVersion = "0.1.0",
        defaultProfileName = { "main" },
        onTargetChanging = { targetChanges += it },
        events = { name, fields -> events += name + fields.joinToString(prefix = " ") { "${it.first}=${it.second}" } },
        clock = { now },
        io = StandardTestDispatcher(testScheduler),
    )

    /** One process: its tasks end with [life]. */
    private fun TestScope.tasks(life: Job = Job()): ProfileTasks = ProfileTasks(
        CoroutineScope(StandardTestDispatcher(testScheduler) + life),
        repo,
        connections(),
        journal,
        events = { name, fields -> events += name + fields.joinToString(prefix = " ") { "${it.first}=${it.second}" } },
        clock = { now },
    )

    private fun ProfileTasks.failure(id: String) = assertIs<PairState.Failed>(pairing.value[id]).why

    @Test
    fun `a double tap sends one Pair`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        gate = CompletableDeferred()
        assertTrue(t.pair(p.id, "K7QM-2XP4", "Galaxy"))
        assertFalse(t.pair(p.id, "K7QM-2XP4", "Galaxy"))
        assertEquals(PairState.Running, t.pairing.value[p.id])
        t.clearPair(p.id)
        assertEquals(PairState.Running, t.pairing.value[p.id], "a running Pair can't be cleared away")
        advanceUntilIdle()
        assertFalse(t.pair(p.id, "K7QM-2XP4", "Galaxy"))
        gate!!.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("K7QM-2XP4"), codes)
        assertEquals(PairState.Done, t.pairing.value[p.id])
        assertTrue(repo.profiles.value.single().paired)
        assertTrue(journal.all().isEmpty())
        assertTrue(t.leftovers.value.isEmpty())
        t.clearPair(p.id)
        assertNull(t.pairing.value[p.id])
    }

    @Test
    fun `an answer that never came leaves a Device the user is told of, until paired and checked`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        val works = pairAnswer
        pairAnswer = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.AnswerLost, t.failure(p.id))
        assertEquals(setOf(p.id), t.leftovers.value)

        // The same code again: the first Pair used it up, and that is what the user reads.
        pairAnswer = { ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "") }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.CodeRefused(afterLostAnswer = true), t.failure(p.id))

        // A new code works; the extra Device is still there.
        pairAnswer = works
        t.pair(p.id, "AAAA-BBBB", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairState.Done, t.pairing.value[p.id])
        assertEquals(setOf(p.id), t.leftovers.value)
        assertEquals(setOf(p.id), tasks().leftovers.value, "also after a restart")
        t.leftoverChecked(p.id)
        assertTrue(t.leftovers.value.isEmpty())
        assertTrue(journal.all().isEmpty())
    }

    @Test
    fun `a Pair that never left the phone leaves nothing and keeps the code`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        pairAnswer = { ApiResult.Unreachable("ConnectException") }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.NotReached, t.failure(p.id))
        assertTrue(t.leftovers.value.isEmpty())
        assertTrue(journal.all().isEmpty())
        pairAnswer = { ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "") }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.CodeRefused(afterLostAnswer = false), t.failure(p.id))
    }

    @Test
    fun `the process ends while Pair waits, before and after the Profile was stored`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val life = Job()
        gate = CompletableDeferred()
        tasks(life).pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        life.cancelAndJoin()
        // The next process: nothing runs, and the Profile says a Device may be listed.
        val next = tasks()
        assertNull(next.pairing.value[p.id])
        assertEquals(setOf(p.id), next.leftovers.value)
        next.leftoverChecked(p.id)

        // Ended right after the Profile was stored, before the journal was cleared: it did pair.
        journal.put(p.id, PairJournal.Entry(lostBefore = false, deviceId = null))
        gate = null
        connections().pair(p.id, "AAAA-BBBB", "Galaxy")
        assertTrue(tasks().leftovers.value.isEmpty())
        assertTrue(journal.all().isEmpty())

        // The same for pairing again: the Device id tells the old pairing from the new one.
        val old = repo.profiles.value.single().connection!!.deviceId
        journal.put(p.id, PairJournal.Entry(lostBefore = false, deviceId = old))
        assertEquals(setOf(p.id), tasks().leftovers.value)

        // A Profile removed meanwhile has no entry.
        journal.put("gone", PairJournal.Entry(lostBefore = false, deviceId = null))
        assertFalse("gone" in tasks().leftovers.value)
        assertFalse("gone" in journal.all())
    }

    @Test
    fun `every failure of Pair as the user needs it`() {
        fun of(status: Int, code: String, retry: Long? = null) = PairFailure.of(ApiResult.Error(status, code, "m", retry), lostBefore = false)
        assertEquals(PairFailure.DeviceLimit, of(403, ErrorCode.PLAN_LIMIT))
        assertEquals(PairFailure.TooManyTries(6), of(429, ErrorCode.RATE_LIMITED, 6))
        assertEquals(PairFailure.NameRefused, of(422, ErrorCode.VALIDATION_FAILED))
        assertEquals(PairFailure.StoreBusy, of(0, ErrorCode.CREDENTIAL_STORE_UNAVAILABLE))
        assertEquals(PairFailure.NotStoredUndone, of(201, ErrorCode.CREDENTIAL_STORE_UNAVAILABLE))
        assertEquals(PairFailure.NotStored, of(201, ErrorCode.CREDENTIAL_NOT_STORED))
        assertEquals(PairFailure.ProfileGone, of(0, ErrorCode.PROFILE_NOT_FOUND))
        assertEquals(PairFailure.BadAnswer, of(201, ErrorCode.INVALID_RESPONSE))
        assertEquals(PairFailure.AnswerLost, of(504, ErrorCode.HTTP_ERROR))
        assertEquals(PairFailure.Refused(503, "m"), of(503, ErrorCode.HTTP_ERROR))
        assertEquals(PairFailure.Refused(404, "m"), of(404, ErrorCode.HTTP_ERROR))
        assertEquals(
            setOf(PairFailure.AnswerLost, PairFailure.NotStored, PairFailure.BadAnswer),
            listOf(PairFailure.AnswerLost, PairFailure.NotStored, PairFailure.BadAnswer, PairFailure.NotStoredUndone, PairFailure.StoreBusy, PairFailure.NotReached, PairFailure.DeviceLimit).filter { it.mayBeListed }.toSet(),
        )
    }

    @Test
    fun `a Pair the phone can't write down is undone, and nothing is half stored`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        failWrites = true
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.NotStoredUndone, t.failure(p.id))
        assertEquals(1, unpairs)
        assertNull(credentials.get(p.id))
        assertFalse(repo.profiles.value.single().paired)
        assertTrue(t.leftovers.value.isEmpty())
        assertTrue(events.none { "space" in it || "K7QM" in it || "dvc_" in it }, events.toString())
    }

    @Test
    fun `setUp gives an unpaired Profile its target, and a paired one keeps its own`() = runTest {
        val c = connections()
        val p = repo.ensureDefaultProfile("main")
        c.setUp(p.id, "main", platform)
        assertTrue(targetChanges.isEmpty())
        assertEquals(custom, c.setUp(p.id, "shop", custom)!!.target)
        assertEquals(listOf(p.id), targetChanges, "what was allowed for the old address ends first")
        c.pair(p.id, "x", "Galaxy")
        val paired = c.setUp(p.id, "renamed", platform)!!
        assertEquals("renamed", paired.name)
        assertEquals(custom, paired.target)
        assertEquals(1, targetChanges.size)
        val added = c.setUp(null, "second", platform)!!
        assertEquals(listOf(p.id, added.id), repo.profiles.value.map { it.id })
        assertNull(c.setUp("gone", "x", platform))
    }

    @Test
    fun `removal once for a double tap, kept while Unpair fails, and the extra Device is told`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        journal.put(p.id, PairJournal.LEFTOVER)
        val again = tasks()

        unpairAnswer = ApiResult.Unreachable("ConnectException")
        assertTrue(again.remove(p.id, evenIfUnpairFails = false))
        assertFalse(again.remove(p.id, evenIfUnpairFails = false))
        advanceUntilIdle()
        assertEquals(1, unpairs)
        assertEquals(RemoveState.UnpairFailed(ApiResult.Unreachable("ConnectException")), again.removing.value[p.id])
        assertEquals(p.id, repo.profiles.value.single().id)

        unpairAnswer = ApiResult.Ok(Unit)
        again.remove(p.id, evenIfUnpairFails = false)
        advanceUntilIdle()
        // Unpaired itself, but the Device of the lost Pair is still in the dashboard.
        assertEquals(RemoveState.Removed(deviceStillListed = true), again.removing.value[p.id])
        assertTrue(again.leftovers.value.isEmpty())
        assertTrue(journal.all().isEmpty())
        assertFalse(repo.profiles.value.single().id == p.id)

        // Already gone: nothing to tell.
        again.clearRemoval(p.id)
        again.remove(p.id, evenIfUnpairFails = false)
        advanceUntilIdle()
        assertEquals(RemoveState.Removed(deviceStillListed = false), again.removing.value[p.id])
    }

    @Test
    fun `a refresh says when it worked, and why not`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertTrue(t.refresh(p.id))
        assertFalse(t.refresh(p.id))
        advanceUntilIdle()
        assertEquals(RefreshState.Done(now), t.refreshing.value[p.id])
        assertTrue(repo.profiles.value.single().connection!!.cards.isEmpty())
        cardsAnswer = ApiResult.Error(429, ErrorCode.RATE_LIMITED, "", 5)
        t.refresh(p.id)
        advanceUntilIdle()
        assertIs<RefreshState.Failed>(t.refreshing.value[p.id])
        cardsAnswer = ApiResult.Ok(CardsResponse(StubDeviceApi.SAMPLE_CARDS, emptyList()))
        failWrites = true
        t.refresh(p.id)
        advanceUntilIdle()
        assertEquals(RefreshState.PhoneStorage, t.refreshing.value[p.id])
        failWrites = false
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairState.Done, t.pairing.value[p.id])
        assertNull(t.refreshing.value[p.id], "what an earlier refresh said is about the old pairing")
    }
}
