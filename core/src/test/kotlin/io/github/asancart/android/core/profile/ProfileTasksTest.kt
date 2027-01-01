package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.CardsResponse
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.PairRequest
import io.github.asancart.android.core.deviceapi.PairResponse
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
        override fun persist(profiles: List<Profile>, removed: Set<String>) {
            if (failWrites) throw IOException("no space left")
        }
    }
    private val credentials = InMemoryCredentialStore()
    private var noteFails = false
    private val stored = InMemoryPairJournal()
    private val journal = object : PairJournal by stored {
        override fun put(key: String, entry: PairJournal.Entry) = !noteFails && stored.put(key, entry)
    }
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
    private var cardsCalls = 0
    private var lastCredential: String? = null
    private val usedForUnpair = mutableListOf<String?>()

    private val api = object : DeviceApi by StubDeviceApi() {
        override suspend fun pair(request: PairRequest): ApiResult<PairResponse> {
            codes += request.pairingCode
            gate?.await()
            return pairAnswer()
        }

        override suspend fun unpair(): ApiResult<Unit> {
            unpairs++
            usedForUnpair += lastCredential
            gate?.await()
            return unpairAnswer
        }

        override suspend fun cards(): ApiResult<CardsResponse> = cardsAnswer.also { cardsCalls++ }
    }

    private fun TestScope.connections() = ProfileConnections(
        profiles = repo,
        credentials = credentials,
        apiFor = { _, credential -> api.also { lastCredential = credential } },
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

    private fun lost() = Leftover(platform.baseUrl, setOf("Galaxy"), answerLost = true)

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
    fun `what waits is noted for its Shop before the Pair, and without that none is sent`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val asked = mutableListOf<Profile>()
        var ok = false
        val t = ProfileTasks(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()), repo, connections(), journal, clock = { now }, beforePair = { asked += it; ok })
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.PhoneStorage, t.failure(p.id))
        assertFalse(repo.profiles.value.single().paired)
        ok = true
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertTrue(repo.profiles.value.single().paired)
        assertEquals(listOf(false, false), asked.map { it.paired })
    }

    @Test
    fun `after a Pair with another Shop the user is told that the Profile is off, and not after one with the same`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        fun pairAgain(code: String) {
            t.pair(p.id, code, "Galaxy")
            advanceUntilIdle()
            t.clearPair(p.id)
        }
        pairAgain("K7QM-2XP4")
        repo.update(p.id) { it.copy(cardBindings = listOf(CardBinding("700717", "t", listOf(it.connection!!.cards.first().cardKey))), enabled = true, enabledAt = now) }
        pairAgain("K7QM-2XP5")
        assertEquals(emptyMap(), t.movedFrom.value)
        assertTrue(repo.profiles.value.single().enabled)
        pairAnswer = { ApiResult.Ok(PairResponse("dev-x", "dvc_x", ShopRef("other", "another"), emptyList(), emptyList())) }
        pairAgain("K7QM-2XP6")
        assertEquals(mapOf(p.id to StubDeviceApi.SAMPLE_SHOP.name), t.movedFrom.value)
        assertFalse(repo.profiles.value.single().enabled)
        t.movedRead(p.id)
        assertEquals(emptyMap(), t.movedFrom.value)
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
        assertEquals(mapOf(p.id to lost()), t.leftovers.value)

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
        assertEquals(mapOf(p.id to lost()), t.leftovers.value)
        assertEquals(mapOf(p.id to lost()), tasks().leftovers.value, "also after a restart")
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
        assertEquals(mapOf(p.id to lost()), next.leftovers.value)
        next.leftoverChecked(p.id)

        // Ended right after the Profile was stored, before the journal was cleared: it did pair.
        journal.put(p.id, PairJournal.Entry(platform.baseUrl, running = PairJournal.Running(null, credentialLost = false, "Galaxy")))
        gate = null
        connections().pair(p.id, "AAAA-BBBB", "Galaxy")
        assertTrue(tasks().leftovers.value.isEmpty())
        assertTrue(journal.all().isEmpty())

        // The same for pairing again: the Device id tells the old pairing from the new one.
        val old = repo.profiles.value.single().connection!!.deviceId
        journal.put(p.id, PairJournal.Entry(platform.baseUrl, running = PairJournal.Running(old, credentialLost = false, "Galaxy")))
        assertEquals(mapOf(p.id to lost()), tasks().leftovers.value)

        // The same again after a credential that was lost: paired since, so the old Device is the extra one.
        journal.put(p.id, PairJournal.Entry(platform.baseUrl, running = PairJournal.Running("dev-0", credentialLost = true, "Galaxy", oldName = "Old")))
        assertEquals(mapOf(p.id to Leftover(platform.baseUrl, setOf("Old"), answerLost = false, replaced = true)), tasks().leftovers.value)

        // Of a Profile removed meanwhile, the note stays (qa-91 S1).
        journal.put("gone", PairJournal.Entry(custom.baseUrl, running = PairJournal.Running(null, credentialLost = false, "Galaxy")))
        val after = tasks()
        assertFalse("gone" in after.leftovers.value)
        assertFalse("gone" in journal.all())
        assertEquals(mapOf(custom.baseUrl to setOf("Galaxy")), after.elsewhere.value)
        assertEquals(mapOf(custom.baseUrl to setOf("Galaxy")), tasks().elsewhere.value, "also after another restart")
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
        assertNull(credentials.stored(p.id))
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
        journal.put(p.id, PairJournal.Entry(platform.baseUrl, left = lost()))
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
        assertFalse(repo.profiles.value.single().id == p.id)
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), again.elsewhere.value)
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), tasks().elsewhere.value, "until the user has read it")
        again.elsewhereRead(platform.baseUrl)
        assertTrue(again.elsewhere.value.isEmpty())
        assertTrue(journal.all().isEmpty())

        // Already gone: nothing to tell.
        again.clearRemoval(p.id)
        again.remove(p.id, evenIfUnpairFails = false)
        advanceUntilIdle()
        assertEquals(RemoveState.Removed(deviceStillListed = false), again.removing.value[p.id])
        assertTrue(again.elsewhere.value.isEmpty())
    }

    @Test
    fun `removed while its Pair waits, and the answer is lost - the note outlives the Profile (qa-91 S1)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        gate = CompletableDeferred()
        pairAnswer = { ApiResult.Unreachable("SocketException", maybeReceived = true) }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        t.remove(p.id, evenIfUnpairFails = false)
        advanceUntilIdle()
        assertEquals(RemoveState.Running, t.removing.value[p.id])
        gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(RemoveState.Removed(deviceStillListed = true), t.removing.value[p.id])
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), t.elsewhere.value)
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), tasks().elsewhere.value)
        assertEquals(1, journal.all().size, "nothing under the Profile's own id")
    }

    /** The removal has its turn as soon as the Pair is over, which may be before its result is written down. */
    @Test
    fun `the removal waits for what its Pair has to say`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val inner = StandardTestDispatcher(testScheduler)
        var holdNext = false
        var held: (() -> Unit)? = null
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (holdNext) {
                    holdNext = false
                    held = { inner.dispatch(context, block) }
                } else {
                    inner.dispatch(context, block)
                }
            }
        }
        val t = ProfileTasks(CoroutineScope(dispatcher + Job()), repo, connections(), journal, clock = { now })
        gate = CompletableDeferred()
        pairAnswer = { ApiResult.Unreachable("SocketException", maybeReceived = true) }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        t.remove(p.id, evenIfUnpairFails = false)
        advanceUntilIdle()
        // The next thing the tasks' own dispatcher gets is the Pair's result.
        holdNext = true
        gate!!.complete(Unit)
        advanceUntilIdle()
        assertFalse(repo.profiles.value.any { it.id == p.id }, "the removal itself is done")
        held!!()
        advanceUntilIdle()
        assertEquals(RemoveState.Removed(deviceStillListed = true), t.removing.value[p.id])
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), t.elsewhere.value)
    }

    @Test
    fun `removed while its Pair waits, and the answer arrives - unpaired, nothing to tell`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        gate = CompletableDeferred()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        t.remove(p.id, evenIfUnpairFails = false)
        advanceUntilIdle()
        gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, unpairs)
        assertEquals(RemoveState.Removed(deviceStillListed = false), t.removing.value[p.id])
        assertTrue(t.elsewhere.value.isEmpty() && journal.all().isEmpty())
        assertNull(credentials.stored(p.id))
    }

    @Test
    fun `removed although Unpair failed - told after a restart too`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        unpairAnswer = ApiResult.Unreachable("ConnectException")
        t.remove(p.id, evenIfUnpairFails = true)
        advanceUntilIdle()
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), tasks().elsewhere.value)
    }

    @Test
    fun `paired again after its credential was lost - the old Device is still active (qa-91 S2)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        credentials.delete(p.id)
        // Refused at first: still nothing but the old Device, which the Profile shows as lost.
        val works = pairAnswer
        pairAnswer = { ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "") }
        t.pair(p.id, "AAAA-BBBB", "Galaxy")
        advanceUntilIdle()
        assertTrue(t.leftovers.value.isEmpty())
        pairAnswer = works
        t.pair(p.id, "AAAA-CCCC", "Galaxy")
        advanceUntilIdle()
        assertEquals(mapOf(p.id to Leftover(platform.baseUrl, setOf("Galaxy"), answerLost = false, replaced = true)), t.leftovers.value)
        assertEquals(t.leftovers.value, tasks().leftovers.value)
    }

    @Test
    fun `the note names every Device that can be the extra one (T4_56)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        val works = pairAnswer
        pairAnswer = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        t.pair(p.id, "AAAA-BBBB", "Shop phone")
        advanceUntilIdle()
        assertEquals(setOf("Galaxy", "Shop phone"), t.leftovers.value.getValue(p.id).names)
        assertEquals(t.leftovers.value, tasks().leftovers.value)
        pairAnswer = works
        t.pair(p.id, "AAAA-CCCC", "Third")
        advanceUntilIdle()
        assertEquals(setOf("Galaxy", "Shop phone"), t.leftovers.value.getValue(p.id).names, "not the one in use")
        unpairAnswer = ApiResult.Unreachable("ConnectException")
        t.remove(p.id, evenIfUnpairFails = true)
        advanceUntilIdle()
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy", "Shop phone", "Third")), t.elsewhere.value)
        assertEquals(t.elsewhere.value, tasks().elsewhere.value)
    }

    /** "The last contact is never" tells the extra Device from this phone's own only once that one was heard of. */
    @Test
    fun `paired with a note left, the new Device is heard of at once (T4_56)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(0, cardsCalls, "nothing to tell apart")
        val works = pairAnswer
        repo.update(p.id) { it.copy(connection = it.connection!!.copy(revokedAt = now)) }
        pairAnswer = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        t.pair(p.id, "AAAA-BBBB", "Galaxy")
        advanceUntilIdle()
        assertEquals(0, cardsCalls)
        pairAnswer = works
        t.pair(p.id, "AAAA-CCCC", "Galaxy")
        advanceUntilIdle()
        assertEquals(1, cardsCalls)
        assertNull(t.refreshing.value[p.id], "the user didn't ask for it")
    }

    @Test
    fun `a revoked pairing that a new one replaces is unpaired once, whatever the answer (T4_56)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        val old = credentials.stored(p.id)!!
        fun revoke() = repo.update(p.id) { it.copy(connection = it.connection!!.copy(revokedAt = now)) }
        revoke()
        // Refused: the old pairing stays, and so may its Device.
        val works = pairAnswer
        pairAnswer = { ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "") }
        t.pair(p.id, "AAAA-BBBB", "Galaxy")
        advanceUntilIdle()
        assertEquals(0, unpairs)
        pairAnswer = works
        for (answer in listOf(ApiResult.Ok(Unit), ApiResult.Error(401, ErrorCode.UNAUTHORIZED, ""), ApiResult.Unreachable("ConnectException"))) {
            unpairs = 0
            unpairAnswer = answer
            t.pair(p.id, "AAAA-CCCC", "Galaxy")
            advanceUntilIdle()
            assertEquals(1, unpairs, answer.toString())
            val now = repo.profiles.value.single()
            assertTrue(now.paired && !now.revoked, "a 401 for the old pairing says nothing about the new one")
            assertEquals(PairState.Done, t.pairing.value[p.id])
            assertTrue(t.leftovers.value.isEmpty())
            revoke()
        }
        assertTrue(old in usedForUnpair, "with the credential it had")
    }

    @Test
    fun `a note about the service before stays when the Profile gets another`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        val works = pairAnswer
        pairAnswer = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        connections().setUp(p.id, "main", custom)
        pairAnswer = works
        t.pair(p.id, "x", "Galaxy")
        advanceUntilIdle()
        assertTrue(t.leftovers.value.isEmpty())
        assertEquals(mapOf(platform.baseUrl to setOf("Galaxy")), t.elsewhere.value)
    }

    @Test
    fun `no Pair is sent when the phone can't note it (qa-91 S3)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        noteFails = true
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.PhoneStorage, t.failure(p.id))
        assertFalse(t.failure(p.id).mayBeListed)
        assertTrue(codes.isEmpty())
        assertTrue(t.leftovers.value.isEmpty())
        noteFails = false
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairState.Done, t.pairing.value[p.id])
    }

    @Test
    fun `the same code taken after a lost answer - it works once, so no Device is extra`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = tasks()
        val works = pairAnswer
        val lose = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        suspend fun pair(code: String, answer: () -> ApiResult<PairResponse>) {
            pairAnswer = answer
            t.pair(p.id, code, "Galaxy")
            advanceUntilIdle()
        }
        pair("K7QM-2XP4", lose)
        pair("K7QM-2XP4", lose)
        assertEquals(mapOf(p.id to lost()), t.leftovers.value)
        pair("K7QM-2XP4", works)
        assertTrue(t.leftovers.value.isEmpty() && journal.all().isEmpty())

        // Two codes were lost: one of them may have been used up.
        pair("AAAA-BBBB", lose)
        pair("AAAA-CCCC", lose)
        pair("AAAA-CCCC", works)
        assertEquals(1, t.leftovers.value.size)
        t.leftoverChecked(p.id)

        // Taken by the service, but not stored here: that Device is real, whatever the code does next.
        pair("AAAA-DDDD", lose)
        pair("AAAA-DDDD") { ApiResult.Error(201, ErrorCode.CREDENTIAL_NOT_STORED, "") }
        pair("AAAA-DDDD", works)
        assertEquals(1, t.leftovers.value.size)
    }

    @Test
    fun `another Profile's Device in use at the same service is known (qa-91 N2)`() = runTest {
        val a = repo.ensureDefaultProfile("main")
        val b = repo.add("two", platform)
        val t = tasks()
        t.pair(a.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        val works = pairAnswer
        pairAnswer = { ApiResult.Unreachable("SocketTimeoutException", maybeReceived = true) }
        t.pair(b.id, "AAAA-BBBB", "Galaxy")
        advanceUntilIdle()
        pairAnswer = works
        t.pair(b.id, "AAAA-CCCC", "Galaxy")
        advanceUntilIdle()
        // The other one's Device doesn't work any more, or is somewhere else.
        repo.update(a.id) { it.copy(connection = it.connection!!.copy(revokedAt = now)) }
        assertFalse(repo.profiles.value.worksAt(custom.baseUrl))
        assertFalse(repo.profiles.value.worksAt(platform.baseUrl, exceptId = b.id))
        assertTrue(repo.profiles.value.worksAt(platform.baseUrl))
    }

    @Test
    fun `no Pair for a Profile that is gone`() = runTest {
        val t = tasks()
        t.pair("gone", "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals(PairFailure.ProfileGone, t.failure("gone"))
        assertTrue(codes.isEmpty() && journal.all().isEmpty())
    }

    @Test
    fun `a new name waits for no Pair, a new service does (qa-91 S6)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val c = connections()
        val t = ProfileTasks(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()), repo, c, journal, clock = { now })
        gate = CompletableDeferred()
        t.pair(p.id, "K7QM-2XP4", "Galaxy")
        advanceUntilIdle()
        assertEquals("shop", c.setUp(p.id, "shop", platform)!!.name)
        val other = async { c.setUp(p.id, "other", custom) }
        advanceUntilIdle()
        assertFalse(other.isCompleted)
        gate!!.complete(Unit)
        val after = other.await()!!
        assertTrue(after.paired)
        assertEquals("other", after.name)
        assertEquals(platform, after.target, "paired meanwhile")
        assertNotNull(credentials.stored(p.id))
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
