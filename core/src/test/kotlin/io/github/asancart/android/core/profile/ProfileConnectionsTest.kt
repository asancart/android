package io.github.asancart.android.core.profile

import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.Bank
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.CardsResponse
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ErrorCode
import io.github.asancart.android.core.deviceapi.PairRequest
import io.github.asancart.android.core.deviceapi.PairResponse
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T4.3: Pair with the Platform and a custom target, Cards refresh, revoked state, removal with Unpair. */
class ProfileConnectionsTest {
    private val platform = ApiTarget.platform("https://api.example.test")
    private val custom = ApiTarget.custom(TargetUrl.Valid("https://pay.example.com"))
    private val now = Instant.parse("2026-11-17T08:00:00Z")

    /** One fake target per base URL; records which credential each call carried. */
    private inner class Target(val baseUrl: String) {
        val calls = mutableListOf<String>()
        var pairAnswer: ApiResult<PairResponse> = ApiResult.Ok(paired(cred(baseUrl)))
        var cardsAnswer: ApiResult<CardsResponse> = ApiResult.Ok(CardsResponse(listOf(card2), listOf(mellat)))
        var unpairAnswer: ApiResult<Unit> = ApiResult.Ok(Unit)
        var lastPair: PairRequest? = null

        /** When set, a cards call says it started, then waits for the gate before it answers. */
        var cardsStarted: CompletableDeferred<Unit>? = null
        var cardsGate: CompletableDeferred<Unit>? = null

        fun api(credential: String?): DeviceApi = object : DeviceApi by StubDeviceApi() {
            private fun fail() {
                // As a header the platform won't send would throw, quoting it (qa-40 (b)).
                if (baseUrl in throwing) throw IllegalArgumentException("Unexpected char 0x0d in header value: Bearer dvc_x\r\nX-Evil: 1")
                if (baseUrl in cancelling) throw CancellationException("cancelled")
            }

            override suspend fun pair(request: PairRequest): ApiResult<PairResponse> {
                calls += "pair cred=$credential"
                lastPair = request
                return pairAnswer
            }

            override suspend fun cards(): ApiResult<CardsResponse> {
                calls += "cards cred=$credential"
                fail()
                cardsStarted?.complete(Unit)
                cardsGate?.await()
                return cardsAnswer
            }

            override suspend fun unpair(): ApiResult<Unit> {
                calls += "unpair cred=$credential"
                fail()
                return unpairAnswer
            }
        }
    }

    private val card1 = Card("c1", "ck_1", "6037 99•• •••• 4821", "melli")
    private val card2 = Card("c2", "ck_2", "6104 33•• •••• 1907", "mellat")
    private val melli = Bank("melli", "بانک ملی", emptyList())
    private val mellat = Bank("mellat", "بانک ملت", listOf("reference"))

    private fun paired(credential: String) = PairResponse("dev-1", credential, ShopRef("s1", "کافه نارنج"), listOf(card1), listOf(melli))

    /** The credential a fake target hands out: a Bearer token (REQ-DEV-030). */
    private fun cred(url: String) = "dvc_" + url.filter(Char::isLetterOrDigit)

    private val targets = mutableMapOf<String, Target>()
    private val throwing = mutableSetOf<String>()
    private val cancelling = mutableSetOf<String>()
    private fun target(url: String) = targets.getOrPut(url) { Target(url) }

    private var ids = 0
    private val repo = InMemoryProfileRepository(platform, newId = { "p${++ids}" })
    private val credentials = InMemoryCredentialStore()
    private val removed = mutableListOf<String>()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val connections = ProfileConnections(
        profiles = repo,
        credentials = credentials,
        apiFor = { t, cred -> target(t.baseUrl).api(cred) },
        appVersion = "0.1.0",
        defaultProfileName = { "پروفایل اصلی" },
        onRemoved = { removed += it },
        events = { name, fields -> events += name + fields.joinToString(prefix = " ") { "${it.first}=${it.second}" } },
        clock = { now },
        onCards = { id, shop, from -> askedFor += Triple(id, shop, from) },
    )
    private val askedFor = mutableListOf<Triple<String, String, Instant?>>()

    @Test
    fun `pairing the Platform Profile stores the credential and the Shop's Cards (REQ-DEV-001, REQ-APP-023)`() = runTest {
        val p = repo.ensureDefaultProfile("پروفایل اصلی")
        val r = assertIs<ApiResult.Ok<Profile>>(connections.pair(p.id, "K7QM-2XPA", "Galaxy A54")).value

        assertEquals(Connection("dev-1", "Galaxy A54", ShopRef("s1", "کافه نارنج"), listOf(card1), listOf(melli)), r.connection)
        assertEquals(r, repo.profiles.value.single())
        assertEquals(cred(platform.baseUrl), credentials.stored(p.id))
        assertEquals(listOf("pair cred=null"), target(platform.baseUrl).calls)
        assertEquals(PairRequest("K7QM-2XPA", "Galaxy A54", "0.1.0"), target(platform.baseUrl).lastPair)
        assertTrue(r.paired)
        assertFalse(r.revoked)
    }

    @Test
    fun `a custom target pairs with its own address and keeps its own credential (REQ-APP-022)`() = runTest {
        val main = repo.ensureDefaultProfile("main")
        val other = repo.add("فروشگاه دوم", custom)
        connections.pair(main.id, "AAAA-AAAA", "Galaxy")
        connections.pair(other.id, "BBBB-BBBB", "Galaxy")

        assertEquals(listOf("pair cred=null"), target("https://pay.example.com").calls)
        assertEquals(cred(custom.baseUrl), credentials.stored(other.id))
        assertEquals(cred(platform.baseUrl), credentials.stored(main.id))
        assertEquals(custom, repo.profiles.value.first { it.id == other.id }.target)
    }

    @Test
    fun `a failed pairing leaves the Profile and credentials as they were`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        target(platform.baseUrl).pairAnswer = ApiResult.Error(422, ErrorCode.PAIRING_INVALID, "کد اتصال نامعتبر است یا منقضی شده است.")
        assertEquals(ErrorCode.PAIRING_INVALID, assertIs<ApiResult.Error>(connections.pair(p.id, "XXXX-XXXX", "n")).code)
        target(platform.baseUrl).pairAnswer = ApiResult.Unreachable("ConnectException")
        assertIs<ApiResult.Unreachable>(connections.pair(p.id, "XXXX-XXXX", "n"))

        assertNull(repo.profiles.value.single().connection)
        assertNull(credentials.stored(p.id))
    }

    @Test
    fun `Cards refresh replaces Cards and Banks with the credential (REQ-DEV-008)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "K7QM-2XPA", "n")
        val r = assertIs<ApiResult.Ok<Profile>>(connections.refreshCards(p.id)).value

        assertEquals(listOf(card2), r.connection!!.cards)
        assertEquals(listOf(mellat), r.connection!!.banks)
        assertEquals("cards cred=${cred(platform.baseUrl)}", target(platform.baseUrl).calls.last())
    }

    @Test
    fun `what Cards ask for is passed on with the Shop that asked, and nothing when they fail (T4_73)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "K7QM-2XPA", "n")
        val shop = repo.profiles.value.single().connection!!.shop.id
        val t = target(platform.baseUrl)
        connections.refreshCards(p.id)
        t.cardsAnswer = ApiResult.Ok(CardsResponse(listOf(card2), listOf(mellat), now))
        connections.refreshCards(p.id)
        t.cardsAnswer = ApiResult.Error(503, ErrorCode.HTTP_ERROR, "")
        connections.refreshCards(p.id)
        assertEquals(listOf(Triple(p.id, shop, null), Triple(p.id, shop, now)), askedFor)
        assertEquals(shop, assertIs<SendAccess.Ready>(connections.sendAccess(p.id)).shopId)
    }

    @Test
    fun `paired with another Shop, the Bindings of the first go and the Profile is off, with the same one nothing changes`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        val t = target(platform.baseUrl)
        connections.pair(p.id, "AAAA-AAAA", "n")
        val key = repo.profiles.value.single().connection!!.cards.first().cardKey
        repo.update(p.id) { it.copy(cardBindings = listOf(CardBinding("700717", "t", listOf(key))), enabled = true, enabledAt = now) }
        val on = repo.profiles.value.single()
        t.pairAnswer = (t.pairAnswer as ApiResult.Ok).let { a -> ApiResult.Ok(a.value.copy(deviceId = "dev-again")) }
        connections.pair(p.id, "BBBB-BBBB", "n")
        assertEquals(on.copy(connection = repo.profiles.value.single().connection), repo.profiles.value.single())
        assertEquals("dev-again", repo.profiles.value.single().connection!!.deviceId)

        t.pairAnswer = ApiResult.Ok(PairResponse("dev-2", "dvc_second", ShopRef("s2", "فروشگاه دوم"), listOf(card2), listOf(mellat)))
        connections.pair(p.id, "CCCC-CCCC", "n")
        val other = repo.profiles.value.single()
        assertEquals("s2", other.connection!!.shop.id)
        assertEquals(Triple(emptyList<CardBinding>(), false, null), Triple(other.cardBindings, other.enabled, other.enabledAt))

        // A service may give a Card the same key in two Shops: that Binding stays, and counts from the Pair on.
        repo.update(p.id) { it.copy(cardBindings = listOf(CardBinding("700717", "t", listOf(card2.cardKey, "gone"))), enabled = true, enabledAt = now.minusSeconds(86_400)) }
        t.pairAnswer = ApiResult.Ok(PairResponse("dev-3", "dvc_third", ShopRef("s3", "فروشگاه سوم"), listOf(card2), listOf(mellat)))
        connections.pair(p.id, "DDDD-DDDD", "n")
        val third = repo.profiles.value.single()
        assertEquals(Triple(listOf(CardBinding("700717", "t", listOf(card2.cardKey))), true, now), Triple(third.cardBindings, third.enabled, third.enabledAt))
    }

    @Test
    fun `a Card that a Binding names and the refresh leaves out keeps its bank (REQ-APP-007)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "K7QM-2XPA", "n")
        val before = repo.profiles.value.single().connection!!
        val gone = before.cards.first { it.cardKey != card2.cardKey }
        repo.update(p.id) { it.copy(cardBindings = listOf(CardBinding("700717", "t", listOf(gone.cardKey)))) }
        val c = assertIs<ApiResult.Ok<Profile>>(connections.refreshCards(p.id)).value.connection!!
        assertEquals(listOf(card2), c.cards)
        assertEquals(listOf(gone), c.absentCards)
        assertEquals(gone, c.knownCard(gone.cardKey))
        assertTrue(c.banks.any { it.id == gone.bankId })
        // Still so after the next refresh, and gone with its Binding.
        assertEquals(listOf(gone), assertIs<ApiResult.Ok<Profile>>(connections.refreshCards(p.id)).value.connection!!.absentCards)
        repo.update(p.id) { it.copy(cardBindings = emptyList()) }
        val last = assertIs<ApiResult.Ok<Profile>>(connections.refreshCards(p.id)).value.connection!!
        assertTrue(last.absentCards.isEmpty())
        assertEquals(listOf(mellat), last.banks)
    }

    @Test
    fun `refreshing all Cards on start skips unpaired and revoked Profiles (REQ-APP-040)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        repo.add("b", custom)
        connections.pair(a.id, "K7QM-2XPA", "n")
        connections.refreshAllCards()
        assertEquals(1, target(platform.baseUrl).calls.count { it.startsWith("cards") })
        assertTrue(target(custom.baseUrl).calls.isEmpty())

        connections.markRevoked(a.id)
        connections.refreshAllCards()
        assertEquals(1, target(platform.baseUrl).calls.count { it.startsWith("cards") })
    }

    @Test
    fun `a 401 marks the Profile revoked once, and pairing again clears it and keeps Card Bindings (REQ-APP-030)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "K7QM-2XPA", "n")
        repo.update(p.id) { it.copy(cardBindings = listOf(CardBinding("700717", "melli-a", listOf("ck_1")))) }
        target(platform.baseUrl).cardsAnswer = ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "")

        assertTrue(assertIs<ApiResult.Error>(connections.refreshCards(p.id)).unauthorized)
        val revoked = repo.profiles.value.single()
        assertTrue(revoked.revoked)
        assertEquals(now, revoked.connection!!.revokedAt)
        assertFalse(connections.markRevoked(p.id))
        assertEquals(1, events.count { it.startsWith("profile_revoked") })

        target(platform.baseUrl).pairAnswer = ApiResult.Ok(paired("dvc_new"))
        val again = assertIs<ApiResult.Ok<Profile>>(connections.pair(p.id, "NEWC-ODE2", "n")).value
        assertFalse(again.revoked)
        assertEquals("dvc_new", credentials.stored(p.id))
        assertEquals(listOf(CardBinding("700717", "melli-a", listOf("ck_1"))), again.cardBindings)
    }

    @Test
    fun `removing a paired Profile calls Unpair with its credential first (REQ-DEV-009, REQ-APP-040)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        val b = repo.add("b", custom)
        connections.pair(b.id, "BBBB-BBBB", "n")

        assertEquals(Removal.Removed(deviceStillListed = false), connections.remove(b.id, evenIfUnpairFails = false))
        assertEquals("unpair cred=${cred(custom.baseUrl)}", target(custom.baseUrl).calls.last())
        assertEquals(listOf(a.id), repo.profiles.value.map { it.id })
        assertNull(credentials.stored(b.id))
        assertEquals(listOf(b.id), removed)
    }

    @Test
    fun `a revoked or unpaired Profile is removed without Unpair (REQ-APP-040)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        val b = repo.add("b", custom)
        connections.pair(a.id, "K7QM-2XPA", "n")
        connections.markRevoked(a.id)

        assertEquals(Removal.Removed(false), connections.remove(a.id, evenIfUnpairFails = false))
        assertEquals(Removal.Removed(false), connections.remove(b.id, evenIfUnpairFails = false))
        assertTrue(target(platform.baseUrl).calls.none { it.startsWith("unpair") })
        assertTrue(target(custom.baseUrl).calls.isEmpty())
    }

    @Test
    fun `when Unpair fails the Profile stays, or goes with the Device still listed when the user insists`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        val b = repo.add("b", custom)
        connections.pair(b.id, "BBBB-BBBB", "n")
        target(custom.baseUrl).unpairAnswer = ApiResult.Unreachable("ConnectException")

        val kept = assertIs<Removal.UnpairFailed>(connections.remove(b.id, evenIfUnpairFails = false))
        assertIs<ApiResult.Unreachable>(kept.failure)
        assertEquals(listOf(a.id, b.id), repo.profiles.value.map { it.id })
        assertEquals(cred(custom.baseUrl), credentials.stored(b.id))
        assertTrue(removed.isEmpty())

        assertEquals(Removal.Removed(deviceStillListed = true), connections.remove(b.id, evenIfUnpairFails = true))
        assertEquals(listOf(a.id), repo.profiles.value.map { it.id })
        assertNull(credentials.stored(b.id))
    }

    @Test
    fun `a 401 to Unpair means the target already refuses the credential, so it counts as done`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "K7QM-2XPA", "n")
        target(platform.baseUrl).unpairAnswer = ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "")
        assertEquals(Removal.Removed(false), connections.remove(a.id, evenIfUnpairFails = false))
    }

    @Test
    fun `a paired Profile whose credential is lost can't Unpair, so its Device may still be listed (qa-40 (d))`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "K7QM-2XPA", "n")
        credentials.delete(a.id)
        assertTrue(connections.credentialLost(a.id))
        assertEquals(Removal.CredentialLost, connections.remove(a.id, evenIfUnpairFails = false))
        assertEquals(listOf(a.id), repo.profiles.value.map { it.id })
        assertEquals(Removal.Removed(deviceStillListed = true), connections.remove(a.id, evenIfUnpairFails = true))
        assertTrue(target(platform.baseUrl).calls.none { it.startsWith("unpair") })
    }

    @Test
    fun `a lost credential on start is not a 401, no call, not revoked, and removal says the Device may still be listed (qa-40 (d))`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "K7QM-2XPA", "n")
        credentials.delete(a.id)
        val before = target(platform.baseUrl).calls.size

        connections.refreshAllCards()
        assertEquals(ApiResult.NoCredential, connections.refreshCards(a.id))
        val p = repo.profiles.value.single()
        assertFalse(p.revoked)
        assertTrue(connections.credentialLost(a.id))
        assertEquals(before, target(platform.baseUrl).calls.size)
        assertTrue(events.none { it.startsWith("profile_revoked") }, events.toString())
        assertTrue(events.any { it == "cards_refresh_failed profile_id=${a.id}, reason=credential_lost" }, events.toString())

        assertEquals(Removal.CredentialLost, connections.remove(a.id, evenIfUnpairFails = false))
        assertEquals(Removal.Removed(deviceStillListed = true), connections.remove(a.id, evenIfUnpairFails = true))
    }

    @Test
    fun `a target that answers NoCredential doesn't revoke the Profile either`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "K7QM-2XPA", "n")
        target(platform.baseUrl).cardsAnswer = ApiResult.NoCredential
        assertEquals(ApiResult.NoCredential, connections.refreshCards(a.id))
        assertFalse(repo.profiles.value.single().revoked)
    }

    @Test
    fun `a Pair answer whose credential can't be a Bearer token is refused and nothing is stored (qa-40 (b))`() = runTest {
        val p = repo.add("custom", custom)
        for (bad in listOf("dvc_x\r\nX-Evil: 1", "dvc_x\ny", "dvc_x\ty", "dvc_x y", "dvc_کلید", "")) {
            target(custom.baseUrl).pairAnswer = ApiResult.Ok(paired(bad))
            val e = assertIs<ApiResult.Error>(connections.pair(p.id, "CRLF-0001", "n"))
            assertEquals(ErrorCode.INVALID_RESPONSE, e.code)
            assertNull(credentials.stored(p.id))
            assertNull(repo.profiles.value.single { it.id == p.id }.connection)
        }
        for (e in events) assertFalse(e.contains("X-Evil") || e.contains("dvc_x"), e)
    }

    @Test
    fun `a stored credential that is no Bearer token is a lost one, no call, and the Profile can be removed (qa-40 (b))`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "K7QM-2XPA", "n")
        credentials.put(a.id, platform.baseUrl, "dev-1", "dvc_x\r\nX-Evil: 1")
        val before = target(platform.baseUrl).calls.size

        assertEquals(ApiResult.NoCredential, connections.refreshCards(a.id))
        assertEquals(Removal.CredentialLost, connections.remove(a.id, evenIfUnpairFails = false))
        assertEquals(Removal.Removed(deviceStillListed = true), connections.remove(a.id, evenIfUnpairFails = true))
        assertEquals(before, target(platform.baseUrl).calls.size)
        assertNull(credentials.stored(a.id))
    }

    @Test
    fun `the start-up refresh goes on past a Profile whose call throws (qa-40 (b))`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        val b = repo.add("b", custom)
        connections.pair(a.id, "AAAA-AAAA", "n")
        connections.pair(b.id, "BBBB-BBBB", "n")
        throwing += platform.baseUrl

        connections.refreshAllCards()
        assertEquals(listOf(card2), repo.profiles.value.single { it.id == b.id }.connection!!.cards)
        assertTrue(events.any { it == "cards_refresh_failed profile_id=${a.id}, reason=IllegalArgumentException" }, events.toString())
        for (e in events) assertFalse(e.contains("X-Evil"), e)
    }

    @Test
    fun `an Unpair that throws is a failed Unpair, so the Profile can still be removed anyway (qa-40 (b))`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "AAAA-AAAA", "n")
        throwing += platform.baseUrl

        val kept = assertIs<Removal.UnpairFailed>(connections.remove(a.id, evenIfUnpairFails = false))
        assertEquals(ApiResult.Unreachable("IllegalArgumentException"), kept.failure)
        assertEquals(Removal.Removed(deviceStillListed = true), connections.remove(a.id, evenIfUnpairFails = true))
        assertNull(credentials.stored(a.id))
    }

    @Test
    fun `cancellation is never taken for a failure`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "AAAA-AAAA", "n")
        cancelling += platform.baseUrl
        kotlin.test.assertFailsWith<CancellationException> { connections.refreshAllCards() }
        kotlin.test.assertFailsWith<CancellationException> { connections.remove(a.id, evenIfUnpairFails = true) }
        assertEquals(listOf(a.id), repo.profiles.value.map { it.id })
    }

    @Test
    fun `removing the last Profile makes a new default one (REQ-APP-021)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.remove(a.id, evenIfUnpairFails = false)
        val fresh = repo.profiles.value.single()
        assertEquals("پروفایل اصلی", fresh.name)
        assertEquals(platform, fresh.target)
        assertFalse(fresh.id == a.id)
    }

    @Test
    fun `credentials no paired Profile owns are dropped`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        val b = repo.add("b", custom)
        connections.pair(a.id, "AAAA-AAAA", "n")
        // A removal, and a Pair, that the end of the process cut short.
        credentials.put("gone", platform.baseUrl, "dev-1", "dvc_gone")
        credentials.put(b.id, custom.baseUrl, "dev-1", "dvc_cut")
        connections.dropOrphanCredentials()
        assertEquals(cred(platform.baseUrl), credentials.stored(a.id))
        assertNull(credentials.stored("gone"))
        assertNull(credentials.stored(b.id))
    }

    @Test
    fun `the credential of a Pair that is still being written down is not taken for an orphan`() = runTest {
        lateinit var c: ProfileConnections
        lateinit var sweep: Deferred<Unit>
        val store = object : CredentialStore by credentials {
            override fun put(profileId: String, baseUrl: String, deviceId: String, credential: String): Boolean {
                sweep = async(Dispatchers.IO) { c.dropOrphanCredentials() }
                Thread.sleep(100)
                return credentials.put(profileId, baseUrl, deviceId, credential)
            }
        }
        c = connectionsWith(store)
        val a = repo.ensureDefaultProfile("a")
        c.pair(a.id, "AAAA-AAAA", "n")
        sweep.await()
        assertFalse(c.credentialLost(a.id))
        assertEquals(cred(platform.baseUrl), credentials.stored(a.id))
    }

    /** qa-91 S4: every call that carries a credential, for every way a Profile can end up with one of another service. */
    @Test
    fun `a credential never goes to another address than the one that issued it (qa-91 S4)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        suspend fun everyCall() {
            val now = repo.profiles.value.first { it.id == p.id }
            connections.api(now).run { cards(); unpair() }
            (connections.sendAccess(p.id) as? SendAccess.Ready)?.api?.run { cards(); unpair() }
            connections.refreshCards(p.id)
            connections.refreshAllCards()
            connections.remove(p.id, evenIfUnpairFails = false)
        }
        // The process ended between storing the credential and the Profile; then another service is chosen.
        credentials.put(p.id, platform.baseUrl, "dev-1", "dvc_platform")
        connections.setUp(p.id, "main", custom)
        assertNull(credentials.stored(p.id), "deleted with the change")
        // Even one that couldn't be deleted, or whose Profile got its new address some other way.
        credentials.put(p.id, platform.baseUrl, "dev-1", "dvc_platform")
        repo.update(p.id) { it.copy(connection = Connection("dev-1", "n", ShopRef("s", "shop"), listOf(card1), listOf(melli))) }
        everyCall()
        assertTrue(connections.credentialLost(p.id))
        assertTrue(target(custom.baseUrl).calls.none { "dvc_" in it }, target(custom.baseUrl).calls.toString())
        assertEquals(1, repo.profiles.value.size, "kept: Unpair couldn't be called")

        // And not with an older pairing of the same service, whose Device it isn't.
        credentials.put(p.id, custom.baseUrl, "dev-2", "dvc_second")
        everyCall()
        assertTrue(target(custom.baseUrl).calls.none { "dvc_" in it }, target(custom.baseUrl).calls.toString())
    }

    @Test
    fun `events carry ids and codes, never the credential or the pairing code (REQ-OPS-011)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "K7QM-2XPA", "n")
        connections.refreshCards(a.id)
        connections.remove(a.id, evenIfUnpairFails = false)
        assertEquals(listOf("pair_ok", "cards_refreshed", "unpair_ok", "profile_removed"), events.map { it.substringBefore(' ') })
        for (e in events) {
            assertFalse(e.contains("dvc_"), e)
            assertFalse(e.contains("K7QM", ignoreCase = true), e)
        }
    }

    // ---- T4.28, T4.34 ------------------------------------------------------------------------------

    /** A credential store that is fine, out of service (answers so), or throws as the Keystore binder did (qa-43). */
    private class FlakyStore : CredentialStore {
        enum class Mode { OK, UNAVAILABLE, THROWS }

        val mem = InMemoryCredentialStore()
        var mode = Mode.OK
        var putFails = false
        val threads: MutableList<String> = Collections.synchronizedList(mutableListOf())

        private fun boom(): Nothing = throw NullPointerException("Attempt to invoke interface method on a null object reference")

        private fun seen() {
            threads += Thread.currentThread().name
        }

        override fun read(profileId: String, baseUrl: String, deviceId: String?): CredentialRead = when (mode) {
            Mode.OK -> mem.read(profileId, baseUrl, deviceId).also { seen() }
            Mode.UNAVAILABLE -> CredentialRead.Unavailable
            Mode.THROWS -> boom()
        }

        override fun put(profileId: String, baseUrl: String, deviceId: String, credential: String): Boolean = when {
            mode == Mode.THROWS -> boom()
            mode == Mode.UNAVAILABLE || putFails -> false
            else -> mem.put(profileId, baseUrl, deviceId, credential).also { seen() }
        }

        override fun writable(): Boolean = when (mode) {
            Mode.OK -> true
            Mode.UNAVAILABLE -> false
            Mode.THROWS -> boom()
        }

        override fun delete(profileId: String) {
            if (mode == Mode.THROWS) boom()
            mem.delete(profileId)
        }

        override fun retainOnly(profileIds: Set<String>) {
            if (mode == Mode.THROWS) boom()
            mem.retainOnly(profileIds)
        }
    }

    private fun connectionsWith(store: CredentialStore, io: CoroutineDispatcher = Dispatchers.IO) = ProfileConnections(
        profiles = repo,
        credentials = store,
        apiFor = { t, cred -> target(t.baseUrl).api(cred) },
        appVersion = "0.1.0",
        defaultProfileName = { "پروفایل اصلی" },
        onRemoved = { removed += it },
        events = { name, fields -> events += name + fields.joinToString(prefix = " ") { "${it.first}=${it.second}" } },
        clock = { now },
        io = io,
    )

    /** T4.34 (qa-43): with the store out of service no call throws, nothing is lost or revoked, and removal still works. */
    private suspend fun storeOutage(mode: FlakyStore.Mode) {
        val store = FlakyStore()
        val c = connectionsWith(store)
        val a = repo.ensureDefaultProfile("a")
        assertIs<ApiResult.Ok<Profile>>(c.pair(a.id, "AAAA-AAAA", "n"))
        val b = repo.add("b", custom)
        store.mode = mode
        val platformCalls = target(platform.baseUrl).calls.size

        assertEquals(ApiResult.Unreachable(ProfileConnections.STORE_UNAVAILABLE), c.refreshCards(a.id))
        c.refreshAllCards()
        c.dropOrphanCredentials()
        assertFalse(c.credentialLost(a.id))
        assertFalse(repo.profiles.value.first { it.id == a.id }.revoked)
        val kept = assertIs<Removal.UnpairFailed>(c.remove(a.id, evenIfUnpairFails = false))
        assertEquals(ApiResult.Unreachable(ProfileConnections.STORE_UNAVAILABLE), kept.failure)

        // No Pair while the store can't save, so no Device is left paired on the target for nothing.
        val e = assertIs<ApiResult.Error>(c.pair(b.id, "BBBB-BBBB", "n"))
        assertEquals(ErrorCode.CREDENTIAL_STORE_UNAVAILABLE, e.code)
        assertEquals(ApiResult.Error.NO_REQUEST, e.httpStatus)
        assertTrue(target(custom.baseUrl).calls.isEmpty())
        assertEquals(platformCalls, target(platform.baseUrl).calls.size)

        // "Remove anyway" always removes.
        assertEquals(Removal.Removed(deviceStillListed = true), c.remove(a.id, evenIfUnpairFails = true))
        assertEquals(listOf(b.id), repo.profiles.value.map { it.id })

        // The Keystore back: a credential a removal couldn't delete goes with the next orphan sweep.
        store.mode = FlakyStore.Mode.OK
        c.dropOrphanCredentials()
        assertNull(store.mem.stored(a.id))
        assertIs<ApiResult.Ok<Profile>>(c.pair(b.id, "BBBB-BBBB", "n"))
    }

    @Test
    fun `a credential store out of service makes no call throw and loses nothing (T4_34)`() = runTest { storeOutage(FlakyStore.Mode.UNAVAILABLE) }

    @Test
    fun `a credential store that throws makes no call throw and loses nothing (T4_34)`() = runTest { storeOutage(FlakyStore.Mode.THROWS) }

    @Test
    fun `after a Keystore outage a paired Profile works as before (T4_34)`() = runTest {
        val store = FlakyStore()
        val c = connectionsWith(store)
        val a = repo.ensureDefaultProfile("a")
        c.pair(a.id, "AAAA-AAAA", "n")
        store.mode = FlakyStore.Mode.THROWS
        c.refreshAllCards()
        store.mode = FlakyStore.Mode.OK
        assertIs<ApiResult.Ok<Profile>>(c.refreshCards(a.id))
        assertFalse(c.credentialLost(a.id))
        assertEquals(Removal.Removed(false), c.remove(a.id, evenIfUnpairFails = false))
    }

    @Test
    fun `a Pair whose credential can't be stored is undone with Unpair, or says the Device may stay listed (T4_34)`() = runTest {
        val store = FlakyStore().apply { putFails = true }
        val c = connectionsWith(store)
        val a = repo.ensureDefaultProfile("a")

        val undone = assertIs<ApiResult.Error>(c.pair(a.id, "AAAA-AAAA", "n"))
        assertEquals(201, undone.httpStatus)
        assertEquals(ErrorCode.CREDENTIAL_STORE_UNAVAILABLE, undone.code)
        assertEquals(listOf("pair cred=null", "unpair cred=${cred(platform.baseUrl)}"), target(platform.baseUrl).calls)
        assertNull(repo.profiles.value.single().connection)

        target(platform.baseUrl).unpairAnswer = ApiResult.Unreachable("ConnectException")
        val listed = assertIs<ApiResult.Error>(c.pair(a.id, "AAAA-AAAA", "n"))
        assertEquals(ErrorCode.CREDENTIAL_NOT_STORED, listed.code)
        assertNull(repo.profiles.value.single().connection)
        assertTrue(events.any { it.startsWith("pair_failed") && it.endsWith("device_still_listed=true") }, events.toString())
        for (e in events) assertFalse(e.contains("dvc_"), e)
    }

    @Test
    fun `a Profile already removed is AlreadyRemoved, and no other call throws for it (T4_34)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        repo.add("b", custom)
        connections.pair(a.id, "AAAA-AAAA", "n")
        assertEquals(Removal.Removed(false), connections.remove(a.id, evenIfUnpairFails = false))

        assertEquals(Removal.AlreadyRemoved, connections.remove(a.id, evenIfUnpairFails = false))
        assertEquals(Removal.AlreadyRemoved, connections.remove(a.id, evenIfUnpairFails = true))
        assertEquals(ErrorCode.PROFILE_NOT_FOUND, assertIs<ApiResult.Error>(connections.refreshCards(a.id)).code)
        assertEquals(ErrorCode.PROFILE_NOT_FOUND, assertIs<ApiResult.Error>(connections.pair(a.id, "CCCC-CCCC", "n")).code)
        assertFalse(connections.credentialLost(a.id))
        assertFalse(connections.markRevoked(a.id))
        assertEquals(1, target(platform.baseUrl).calls.count { it.startsWith("unpair") })
    }

    @Test
    fun `two removals of one Profile at once remove it once (a double tap, T4_34)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        repo.add("b", custom)
        connections.pair(a.id, "AAAA-AAAA", "n")
        val first = async { connections.remove(a.id, evenIfUnpairFails = false) }
        val second = async { connections.remove(a.id, evenIfUnpairFails = false) }
        assertEquals(setOf(Removal.Removed(false), Removal.AlreadyRemoved), setOf(first.await(), second.await()))
        assertEquals(1, target(platform.baseUrl).calls.count { it.startsWith("unpair") })
        assertEquals(listOf(a.id), removed)
    }

    @Test
    fun `a revoked Profile whose credential is gone is revoked, not credential lost (qa-43 Q8)`() = runTest {
        val a = repo.ensureDefaultProfile("a")
        connections.pair(a.id, "AAAA-AAAA", "n")
        connections.markRevoked(a.id)
        credentials.delete(a.id)
        assertFalse(connections.credentialLost(a.id))
    }

    /** T4.28: a refresh with credential A is in flight; the Profile is paired again (B); then A's answer arrives. */
    private suspend fun kotlinx.coroutines.CoroutineScope.staleAnswer(answer: ApiResult<CardsResponse>): Profile {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "AAAA-AAAA", "n")
        val t = target(platform.baseUrl)
        t.cardsStarted = CompletableDeferred()
        t.cardsGate = CompletableDeferred()
        val refresh = async { connections.refreshCards(p.id) }
        t.cardsStarted!!.await()
        t.pairAnswer = ApiResult.Ok(PairResponse("dev-2", "dvc_second", ShopRef("s2", "فروشگاه دوم"), listOf(card1), listOf(melli)))
        assertIs<ApiResult.Ok<Profile>>(connections.pair(p.id, "BBBB-BBBB", "n"))
        t.cardsAnswer = answer
        t.cardsGate!!.complete(Unit)
        val r = assertIs<ApiResult.Ok<Profile>>(refresh.await()).value
        assertTrue(events.any { it.startsWith("cards_refresh_stale") }, events.toString())
        return r
    }

    @Test
    fun `a late 401 for the old credential doesn't revoke a Profile paired again (T4_28)`() = runTest {
        val r = staleAnswer(ApiResult.Error(401, ErrorCode.UNAUTHORIZED, ""))
        assertFalse(r.revoked)
        assertFalse(repo.profiles.value.single().revoked)
        assertEquals("dvc_second", credentials.stored(r.id))
        assertTrue(events.none { it.startsWith("profile_revoked") }, events.toString())
    }

    @Test
    fun `a late answer for the old pairing doesn't replace the new pairing's Cards (T4_28)`() = runTest {
        val r = staleAnswer(ApiResult.Ok(CardsResponse(listOf(card2), listOf(mellat), now)))
        assertEquals("dev-2", r.connection!!.deviceId)
        assertTrue(askedFor.isEmpty(), "the old Shop gets nothing any more")
        assertEquals(listOf(card1), repo.profiles.value.single().connection!!.cards)
    }

    @Test
    fun `store work runs on the io dispatcher, not the caller's (T4_28)`() = runTest {
        val store = FlakyStore()
        val io = Executors.newSingleThreadExecutor { Thread(it, "pc-io-test") }.asCoroutineDispatcher()
        try {
            val c = connectionsWith(store, io)
            val a = repo.ensureDefaultProfile("a")
            c.pair(a.id, "AAAA-AAAA", "n")
            c.refreshCards(a.id)
            c.remove(a.id, evenIfUnpairFails = false)
            assertTrue(store.threads.isNotEmpty())
            assertTrue(store.threads.all { it == "pc-io-test" }, store.threads.toString())
        } finally {
            io.close()
        }
    }

    // ---- T4.37: qa-51's surviving mutants A9, A13b ----------------------------------------------------

    @Test
    fun `a 401 to the Unpair that undoes a Pair counts as undone (T4_34, A9)`() = runTest {
        val c = connectionsWith(FlakyStore().apply { putFails = true })
        val a = repo.ensureDefaultProfile("a")
        target(platform.baseUrl).unpairAnswer = ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "")

        val undone = assertIs<ApiResult.Error>(c.pair(a.id, "AAAA-AAAA", "n"))
        assertEquals(201, undone.httpStatus)
        assertEquals(ErrorCode.CREDENTIAL_STORE_UNAVAILABLE, undone.code)
        assertEquals(listOf("pair cred=null", "unpair cred=${cred(platform.baseUrl)}"), target(platform.baseUrl).calls)
        assertTrue(events.any { it.startsWith("pair_failed") && it.endsWith("device_still_listed=false") }, events.toString())
        assertNull(repo.profiles.value.single().connection)
    }

    /**
     * Reads as [mem] does. Once [armed], the next read takes its value, says so ([reading]), then waits
     * up to [HOLD_MS] for [go] before it answers: a refresh preempted between reading the credential
     * and applying its answer.
     */
    private class PausingStore : CredentialStore {
        val mem = InMemoryCredentialStore()

        @Volatile
        var armed = false
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)

        override fun read(profileId: String, baseUrl: String, deviceId: String?): CredentialRead {
            val r = mem.read(profileId, baseUrl, deviceId)
            if (armed) {
                armed = false
                reading.countDown()
                go.await(HOLD_MS, TimeUnit.MILLISECONDS)
            }
            return r
        }

        override fun put(profileId: String, baseUrl: String, deviceId: String, credential: String) = mem.put(profileId, baseUrl, deviceId, credential)

        override fun delete(profileId: String) = mem.delete(profileId)

        override fun retainOnly(profileIds: Set<String>) = mem.retainOnly(profileIds)

        companion object {
            const val HOLD_MS = 1_500L
        }
    }

    @Test
    fun `a Pair can't run between a refresh's check of its pairing and its 401, so the new pairing isn't revoked (T4_28, A13b)`() = runTest {
        val store = PausingStore()
        val c = connectionsWith(store)
        val p = repo.ensureDefaultProfile("main")
        c.pair(p.id, "AAAA-AAAA", "n")
        val t = target(platform.baseUrl)
        t.cardsStarted = CompletableDeferred()
        t.cardsGate = CompletableDeferred()
        t.cardsAnswer = ApiResult.Error(401, ErrorCode.UNAUTHORIZED, "")
        val refresh = async { c.refreshCards(p.id) }
        t.cardsStarted!!.await()
        // The 401 is for the pairing the Profile has now; the refresh checks that, then is held.
        store.armed = true
        t.cardsGate!!.complete(Unit)
        assertTrue(withContext(Dispatchers.IO) { store.reading.await(10, TimeUnit.SECONDS) })
        // A Pair now must wait for the refresh to finish; were it let through, the 401 would land on it.
        t.pairAnswer = ApiResult.Ok(PairResponse("dev-2", "dvc_second", ShopRef("s2", "فروشگاه دوم"), listOf(card1), listOf(melli)))
        val pair = async { c.pair(p.id, "BBBB-BBBB", "n") }
        launch { pair.await(); store.go.countDown() }

        assertEquals(401, assertIs<ApiResult.Error>(refresh.await()).httpStatus)
        val paired = assertIs<ApiResult.Ok<Profile>>(pair.await()).value
        assertEquals("dev-2", paired.connection!!.deviceId)
        val now = repo.profiles.value.single()
        assertEquals("dev-2", now.connection!!.deviceId)
        assertFalse(now.revoked, "the new pairing was marked revoked by the old pairing's 401")
        assertEquals("dvc_second", store.mem.stored(p.id))
    }

    @Test
    fun `a refresh answer arriving after the Profile was revoked changes nothing (T4_28, A8)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "AAAA-AAAA", "n")
        val t = target(platform.baseUrl)
        t.cardsStarted = CompletableDeferred()
        t.cardsGate = CompletableDeferred()
        t.cardsAnswer = ApiResult.Ok(CardsResponse(listOf(card2), listOf(mellat)))
        val refresh = async { connections.refreshCards(p.id) }
        t.cardsStarted!!.await()
        // Another call's 401 revokes the Profile while the refresh is out.
        assertTrue(connections.markRevoked(p.id))
        t.cardsGate!!.complete(Unit)
        assertTrue(assertIs<ApiResult.Ok<Profile>>(refresh.await()).value.revoked)
        val now = repo.profiles.value.single()
        assertTrue(now.revoked)
        assertEquals(listOf(card1), now.connection!!.cards)
        assertTrue(events.any { it.startsWith("cards_refresh_stale") }, events.toString())
    }

    @Test
    fun `send access (T4-4) - the credential and its pairing, or why there is none`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        assertEquals(SendAccess.NotPaired, connections.sendAccess(p.id))
        connections.pair(p.id, "AAAA-AAAA", "Galaxy")
        val ready = assertIs<SendAccess.Ready>(connections.sendAccess(p.id))
        assertEquals("dev-1", ready.deviceId)
        assertFalse(ready.revoked)
        ready.api.cards()
        assertEquals("cards cred=${cred(platform.baseUrl)}", target(platform.baseUrl).calls.last())

        connections.markRevoked(p.id)
        assertTrue(assertIs<SendAccess.Ready>(connections.sendAccess(p.id)).revoked)
        credentials.delete(p.id)
        assertEquals(SendAccess.Revoked, connections.sendAccess(p.id))
        repo.update(p.id) { it.copy(connection = it.connection!!.copy(revokedAt = null)) }
        assertEquals(SendAccess.CredentialLost, connections.sendAccess(p.id))
        credentials.put(p.id, platform.baseUrl, "dev-1", "not a credential\n")
        assertEquals(SendAccess.CredentialLost, connections.sendAccess(p.id))
        assertEquals(SendAccess.Gone, connections.sendAccess("nope"))
    }

    @Test
    fun `send access with the credential store out of service is StoreUnavailable (T4-4, T4-34)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "AAAA-AAAA", "Galaxy")
        val down = ProfileConnections(repo, object : CredentialStore by credentials {
            override fun read(profileId: String, baseUrl: String, deviceId: String?): CredentialRead = CredentialRead.Unavailable
        }, { t, c -> target(t.baseUrl).api(c) }, "0.1.0", { "x" }, clock = { now })
        assertEquals(SendAccess.StoreUnavailable, down.sendAccess(p.id))
    }

    @Test
    fun `a 401 for an older pairing never revokes the new one, try again clears only its own pairing (T4-4)`() = runTest {
        val p = repo.ensureDefaultProfile("main")
        connections.pair(p.id, "AAAA-AAAA", "Galaxy")
        assertFalse(connections.markRevokedFor(p.id, "dev-old"))
        assertFalse(repo.profiles.value.single().revoked)
        assertTrue(connections.markRevokedFor(p.id, "dev-1"))
        assertFalse(connections.markRevokedFor(p.id, "dev-1"))
        assertTrue(repo.profiles.value.single().revoked)
        assertFalse(connections.clearRevoked(p.id, "dev-old"))
        assertTrue(repo.profiles.value.single().revoked)
        assertTrue(connections.clearRevoked(p.id, "dev-1"))
        assertFalse(repo.profiles.value.single().revoked)
        assertFalse(connections.clearRevoked(p.id, "dev-1"))
        assertTrue(events.any { it.startsWith("profile_unrevoked") })
    }
}
