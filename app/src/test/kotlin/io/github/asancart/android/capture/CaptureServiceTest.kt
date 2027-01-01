package io.github.asancart.android.capture

import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.Bank
import io.github.asancart.android.core.deviceapi.Card
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ParserTemplateItem
import io.github.asancart.android.core.deviceapi.ParserTemplatesResponse
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.deviceapi.StubDeviceApi
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.BindingRules
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Connection
import io.github.asancart.android.core.profile.InMemoryProfileRepository
import io.github.asancart.android.core.profile.ListProfileRepository
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.SendAccess
import io.github.asancart.android.core.queue.ReportSender
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.template.Direction
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.log.AppLog
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** REQ-APP-010, REQ-APP-011, REQ-APP-015 on the app's real storage (SQLite under Robolectric). */
@RunWith(RobolectricTestRunner::class)
class CaptureServiceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val t0 = Instant.parse("2026-11-12T10:00:00Z")
    // Sample SMS of the design prototype (design/prototype/app.js).
    private val deposit = "\u0628\u0627\u0646\u0643 \u0645\u0644\u064A \u0627\u064A\u0631\u0627\u0646\n\u0627\u0646\u062A\u0642\u0627\u0644:25,000,000+\n\u062D\u0633\u0627\u0628:10000\n\u0645\u0627\u0646\u062F\u0647:198,088,329\n0820-14:21"
    private val unknown = "\u0628\u0627\u0646\u0643 \u0645\u0644\u064A \u0627\u064A\u0631\u0627\u0646\n\u0627\u0646\u062A\u0642\u0627\u0644 \u0627\u0632 6219:5,000,000+\n\u062D\u0633\u0627\u0628:10000\n\u0645\u0627\u0646\u062F\u0647:203,088,329\n0820-09:14"

    private val profiles = InMemoryProfileRepository(ApiTarget.platform("http://10.0.2.2:8080")).apply {
        save(
            Profile(
                id = "p1",
                name = "p",
                target = ApiTarget.platform("http://10.0.2.2:8080"),
                connection = Connection("d", "phone", ShopRef("s", "shop"), listOf(Card("c1", "ck_melli", "6037 99\u2022\u2022 \u2022\u2022\u2022\u2022 4821", "melli")), listOf(Bank("melli", "\u0645\u0644\u06CC", emptyList()))),
                cardBindings = listOf(CardBinding("700717", "melli-account", listOf("ck_melli"))),
                enabled = true,
                enabledAt = t0.minusSeconds(3600),
            ),
        )
    }

    private class FakeInbox : InboxSource {
        val rows = mutableListOf<InboxSms>()
        var failNext = false

        /** Without the read SMS permission. */
        var closed = false

        override fun lastId(): Long? = if (closed) null else rows.maxOfOrNull { it.id } ?: 0

        override fun readSince(mark: InboxMark): List<InboxSms> {
            if (failNext) {
                failNext = false
                throw IllegalStateException("inbox unavailable")
            }
            return if (closed) emptyList() else rows.filter { it.dateMillis > mark.dateMillis || mark.lastId?.let { id -> it.id > id } == true }.sortedBy { it.dateMillis }
        }
    }

    private class Events : AppLog {
        val errors = mutableListOf<String>()

        override fun info(event: String, vararg fields: Pair<String, Any?>) = Unit

        override fun warn(event: String, vararg fields: Pair<String, Any?>) = Unit

        override fun error(event: String, error: Throwable?, vararg fields: Pair<String, Any?>) {
            errors += event
        }
    }

    /** One sample template (written for these tests), or none until [ready]. */
    private class Templates(var ready: Boolean = true) : DeviceApi by StubDeviceApi() {
        private val body =
            """{"schema_version":1,"name":"sample-melli","sender_patterns":["700717"],""" +
                """"pattern":"^بانک ملی ایران\\nانتقالی?:(?<amount>[\\d,]+)(?<sign>[+-])\\nحساب:(?<account>\\d+)\\nمانده:-?[\\d,]+\\n\\d{4}-\\d{2}:\\d{2}$",""" +
                """"direction":{"mode":"sign"},"priority":10}"""

        override suspend fun parserTemplates(since: Instant?): ApiResult<ParserTemplatesResponse> {
            val items = if (ready && since == null) {
                listOf(ParserTemplateItem("sample/1", "melli", "sample-melli", 1, ParserTemplateItem.Status.PUBLISHED, Instant.EPOCH, null, body))
            } else {
                emptyList()
            }
            return ApiResult.Ok(ParserTemplatesResponse(if (ready) Instant.EPOCH.plusSeconds(1) else Instant.EPOCH, items))
        }
    }

    private val inbox = FakeInbox()

    private fun service(store: CaptureStore = CaptureStore(context, null), api: DeviceApi = Templates(), now: Instant = t0, log: AppLog = AppLog.forBuild(false)) = service(store, api, log) { now }

    private fun service(store: CaptureStore, api: DeviceApi, log: AppLog, clock: () -> Instant) = CaptureService(store, profiles, inbox, api, log, clock = clock)

    private fun CaptureService.sync(block: CaptureService.() -> Unit) = runBlocking {
        block()
        idle()
    }

    @Test
    fun firstStartDoesNotImportInboxHistory() {
        inbox.rows += InboxSms(1, "700717", deposit, t0.minusSeconds(60).toEpochMilli())
        val store = CaptureStore(context, null)
        service(store).sync { start() }
        assertTrue(store.pendingCounts().isEmpty())
        assertEquals(t0.toEpochMilli().toString(), store.meta(CaptureStore.KEY_INBOX_CHECKPOINT))
    }

    @Test
    fun rescanHandlesNewInboxRowsOnceAndMovesTheCheckpoint() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        inbox.rows += InboxSms(1, "700717", deposit, t0.plusSeconds(10).toEpochMilli())
        inbox.rows += InboxSms(2, "700717", unknown, t0.plusSeconds(20).toEpochMilli())
        inbox.rows += InboxSms(3, "Bank Mellat", "\u0633\u0644\u0627\u0645", t0.plusSeconds(30).toEpochMilli())
        s.sync { rescan() }
        s.sync { rescan() }
        assertEquals(mapOf("p1" to 1), store.pendingCounts())
        assertEquals(25_000_000L, store.pending("p1").single().amount)
        assertEquals(t0.plusSeconds(10), store.pending("p1").single().smsTime)
        val u = s.unparsed.value.single()
        assertEquals(UnparsedReason.NO_TEMPLATE_MATCHED, u.reason)
        assertEquals(t0.plusSeconds(30).toEpochMilli().toString(), store.meta(CaptureStore.KEY_INBOX_CHECKPOINT))
    }

    @Test
    fun everyWriteThatQueuesAReportGoesThroughTheWakeUpFirst() {
        val store = CaptureStore(context, null)
        val api = Templates(ready = false)
        val s = service(store, api)
        val before = mutableListOf<Int>()
        s.queueing = { write ->
            before += store.pendingCounts()["p1"] ?: 0
            write()
            assertEquals(before.last() + 1, store.pendingCounts()["p1"])
        }
        // No template yet: nothing queued, so nothing to wake for.
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0))) }
        assertTrue(before.isEmpty())
        api.ready = true
        s.sync { reread() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(7200)))) }
        assertEquals(listOf(0, 1), before)
        assertEquals(2, store.pendingCounts()["p1"])
    }

    /** T4.55: the process ended after the removal was stored and before its data was deleted. */
    @Test
    fun theDataOfARemovedProfileGoesAtTheNextStart() {
        val store = CaptureStore(context, null)
        val p1 = profiles.profiles.value.single()
        profiles.save(p1.copy(id = "p2"))
        profiles.save(p1.copy(id = "p3"))
        service(store).sync { start(); onReceived(listOf(IncomingSms("700717", deposit, t0), IncomingSms("700717", unknown, t0))) }
        fun has(id: String) = listOf(store.pendingCount(id), store.unparsed().count { it.profileId == id }, store.sent().count { it.profileId == id }, if (id in store.profileStates()) 1 else 0)
        for (id in listOf("p1", "p2", "p3")) {
            val sent = store.pending(id).single()
            store.enqueue(id, sent.copy(clientReportId = "x-$id"), t0)
            store.settle(id, listOf(sent to ReportResult(sent.clientReportId, ReportResult.Outcome.ACCEPTED)), t0)
            store.setMeta(CaptureStore.KEY_REVOKED_TOLD + id, "t")
            assertEquals(id, listOf(1, 1, 1, 1), has(id))
        }
        // p3 isn't removed: the file it was in couldn't be read, so it is only missing.
        val left = object : ListProfileRepository(ApiTarget.platform("http://10.0.2.2:8080"), { "new" }, profiles.profiles.value.filter { it.id != "p3" }) {
            override fun persist(profiles: List<Profile>, removed: Set<String>) = Unit
        }
        left.remove("p2")
        val s = CaptureService(store, left, inbox, Templates(), AppLog.forBuild(false), clock = { t0 })
        s.sync { start() }
        assertEquals(listOf(0, 0, 0, 0), has("p2"))
        assertEquals(null, store.meta(CaptureStore.KEY_REVOKED_TOLD + "p2"))
        assertEquals(setOf("p1", "p3"), store.profileIds())
        for (id in listOf("p1", "p3")) assertEquals(id, listOf(1, 1, 1, 1), has(id))
        assertEquals("not counted any more", setOf("p1", "p3"), s.unparsed.value.map { it.profileId }.toSet())
        assertEquals(setOf("p1", "p3"), s.queueSizes.value.keys)
    }

    /** A report waits for the Shop it was read for; paired with another one, its SMS is in the list, says so, and isn't read again for the new one. */
    @Test
    fun aDepositThatWaitsForAnotherShopIsListedAndNotReadAgain() {
        val store = CaptureStore(context, null, shopOf = { id -> profiles.profiles.value.firstOrNull { it.id == id }?.connection?.shop?.id })
        val s = service(store)
        s.sync { start(); onReceived(listOf(IncomingSms("700717", deposit, t0), IncomingSms("700717", unknown, t0))) }
        val own = profiles.profiles.value.single().connection!!.shop
        val report = store.pending("p1").single()
        assertEquals(listOf(UnparsedReason.NO_TEMPLATE_MATCHED), s.unparsed.value.map { it.reason })
        profiles.update("p1") { it.copy(connection = it.connection!!.copy(shop = ShopRef("other", "another"))) }
        s.sync { }
        s.sync { }
        val held = s.unparsed.value.single { it.reason == UnparsedReason.OTHER_SHOP && it.waits }
        assertEquals(Triple(deposit, own, true), Triple(held.body, held.shop, held.waits))
        assertEquals(mapOf("p1" to listOf(own.name to 1)), s.waiting.value)
        s.sync { reread(held.id) }
        s.sync { reread() }
        assertEquals("nothing for the new Shop", emptyList<Any>(), store.pending("p1"))
        profiles.update("p1") { it.copy(connection = it.connection!!.copy(shop = own)) }
        s.sync { }
        s.sync { }
        assertEquals("the same one, under its own id", listOf(report), store.pending("p1"))
        assertTrue(s.unparsed.value.none { it.reason == UnparsedReason.OTHER_SHOP })
        // The user can take it off the list, and its report with it.
        profiles.update("p1") { it.copy(connection = it.connection!!.copy(shop = ShopRef("other", "another"))) }
        s.sync { dismiss(held) }
        assertEquals(emptyMap<String, Any>(), store.waitingByShop())
    }

    /**
     * One that no template read, in the list since the first Shop. Paired with another Shop, with a Card Binding for the
     * same sender that reads it now: it isn't reported there. With the first Shop again, it is.
     */
    @Test
    fun anUnreadSmsIsReadAgainForItsOwnShopOnly() {
        val store = CaptureStore(context, null, shopOf = { id -> profiles.profiles.value.firstOrNull { it.id == id }?.connection?.shop?.id })
        val api = Templates(ready = false)
        var time = t0
        val s = service(store, api, AppLog.forBuild(false)) { time }
        // No start, as that would ask for templates while there are none. The first look at the inbox only marks where it is.
        s.sync { rescan(); onReceived(listOf(IncomingSms("700717", deposit, t0))) }
        val first = profiles.profiles.value.single()
        val reason = s.unparsed.value.single().reason
        assertEquals(first.connection!!.shop, s.unparsed.value.single().shop)
        // Its Card Keys are the new Shop's: it would be taken there.
        val moved = first.copy(
            connection = first.connection!!.copy(shop = ShopRef("other", "another"), cards = first.connection!!.cards.map { it.copy(cardKey = "ck_other") }),
            cardBindings = first.cardBindings.map { it.copy(cardKeys = listOf("ck_other")) },
        )
        profiles.update("p1") { moved }
        api.ready = true
        s.sync { refreshQueueSizes() }
        val id = s.unparsed.value.single().id
        assertEquals(UnparsedReason.OTHER_SHOP to false, s.unparsed.value.single().let { it.reason to it.waits })
        s.sync { reread(id) }
        s.sync { reread() }
        assertEquals(emptyList<Any>(), store.pending("p1"))
        assertEquals(1, s.unparsed.value.size)
        // A new one is the new Shop's.
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(7200)))) }
        assertEquals(listOf(listOf("ck_other")), store.pending("p1").map { it.cardKeys })

        // Nor what the inbox still has from before the new listener was turned on, seen or not.
        time = t0.plusSeconds(12_000)
        profiles.update("p1") { moved.copy(enabledAt = t0.plusSeconds(10_000)) }
        inbox.rows += InboxSms(1, "700717", deposit.replace("25,000,000", "26,000,000"), t0.plusSeconds(8_000).toEpochMilli())
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)

        profiles.update("p1") { first }
        s.sync { refreshQueueSizes() }
        assertTrue("the reason it had is back", s.unparsed.value.any { it.id == id && it.reason == reason })
        s.sync { reread(id) }
        assertEquals(listOf(first.cardBindings.first().cardKeys), store.pending("p1").map { it.cardKeys })
    }

    /** T4.68: the file is all that says whom a waiting deposit was for. */
    @Test
    fun aProfileFileThatCouldNotBeReadGoesOnlyWhenNothingWaitsForItsProfiles() {
        val store = CaptureStore(context, null)
        val p1 = profiles.profiles.value.single()
        service(store).sync { start(); onReceived(listOf(IncomingSms("700717", deposit, t0), IncomingSms("700717", unknown, t0))) }
        val queued = store.pending("p1").single()
        var there = true
        fun startWith(vararg now: Profile): Boolean {
            val left = object : ListProfileRepository(ApiTarget.platform("http://10.0.2.2:8080"), { "new" }, now.toList()) {
                override fun persist(profiles: List<Profile>, removed: Set<String>) = Unit

                override fun deleteSetAside() = there.also { there = false }
            }
            CaptureService(store, left, inbox, Templates(), AppLog.forBuild(false), clock = { t0 }).sync { start() }
            return there
        }
        val new = p1.copy(id = "new")
        assertTrue("a report and an SMS wait", startWith(new))
        store.settle("p1", listOf(queued to ReportResult(queued.clientReportId, ReportResult.Outcome.ACCEPTED)), t0)
        assertTrue("an SMS waits", startWith(new))
        store.unparsed().forEach { store.deleteUnparsed(it.id) }
        assertEquals("what was sent before doesn't wait", setOf("p1"), store.profileIds())
        assertTrue("no Profile is paired", startWith(new.copy(connection = null)))
        assertTrue("the only one was revoked", startWith(new.copy(connection = new.connection!!.copy(revokedAt = t0))))
        assertFalse(startWith(new))
    }

    @Test
    fun theReceiverAndTheRescanNeverHandleOneSmsTwice() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
        // The SMS app stores it a moment later; the next start re-scans it.
        inbox.rows += InboxSms(1, "700717", deposit, t0.plusSeconds(6).toEpochMilli())
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)
    }

    @Test
    fun aFailureBetweenQueueAndSeenLeavesNeitherAndTheNextRescanQueuesOnce() {
        // T4.15: the process dies after the report is queued but before the SMS is marked seen.
        val store = CaptureStore(context, null)
        val events = Events()
        val s = service(store, log = events)
        s.sync { start() }
        inbox.rows += InboxSms(1, "700717", deposit, t0.plusSeconds(10).toEpochMilli())
        store.writableDatabase.execSQL("CREATE TRIGGER crash_before_seen BEFORE INSERT ON seen BEGIN SELECT RAISE(ABORT, 'simulated crash'); END")
        s.sync { rescan() }
        assertEquals(listOf("capture_failed"), events.errors)
        assertTrue(store.pendingCounts().isEmpty())
        assertEquals(0, seenRows(store))

        store.writableDatabase.execSQL("DROP TRIGGER crash_before_seen")
        s.sync { rescan() }
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)
        assertEquals(1, seenRows(store))
    }

    private fun seenRows(store: CaptureStore) = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM seen", null).use { c ->
        c.moveToFirst()
        c.getInt(0)
    }

    @Test
    fun aFailingJobIsLoggedAndRetriedNotFatal() {
        val store = CaptureStore(context, null)
        val events = Events()
        val s = service(store, log = events)
        s.sync { start() }
        val checkpoint = store.meta(CaptureStore.KEY_INBOX_CHECKPOINT)
        inbox.rows += InboxSms(1, "700717", deposit, t0.plusSeconds(10).toEpochMilli())
        inbox.failNext = true
        // An uncaught failure would end the app process, and the next start's re-scan would end it again.
        s.sync { rescan() }
        assertEquals(listOf("capture_failed"), events.errors)
        assertEquals(checkpoint, store.meta(CaptureStore.KEY_INBOX_CHECKPOINT))
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)
    }

    @Test
    fun aProfileThatIsOffCapturesNothing() {
        profiles.setEnabled("p1", false)
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0))) }
        assertTrue(store.pendingCounts().isEmpty())
        assertTrue(s.unparsed.value.isEmpty())
    }

    @Test
    fun rereadQueuesAReportOnceTemplatesArriveAndDismissRemoves() {
        val api = Templates(ready = false)
        val store = CaptureStore(context, null)
        val s = service(store, api)
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0), IncomingSms("700717", unknown, t0.plusSeconds(1)))) }
        assertEquals(setOf(UnparsedReason.NO_TEMPLATES), s.unparsed.value.map { it.reason }.toSet())

        api.ready = true
        val first = s.unparsed.value.first { it.body == deposit }.id
        s.sync { reread(first) }
        assertEquals(1, store.pending("p1").size)
        assertEquals(t0, store.pending("p1").single().smsTime)
        assertNull(s.unparsed.value.firstOrNull { it.id == first })

        val other = s.unparsed.value.single()
        assertEquals(UnparsedReason.NO_TEMPLATES, other.reason)
        s.sync { reread() }
        assertEquals(UnparsedReason.NO_TEMPLATE_MATCHED, s.unparsed.value.single().reason)
        s.sync { dismiss(other) }
        assertTrue(s.unparsed.value.isEmpty())
    }

    @Test
    fun theUnparsedListSurvivesARestart() {
        val name = "capture-test.db"
        context.deleteDatabase(name)
        service(CaptureStore(context, name)).sync { onReceived(listOf(IncomingSms("700717", unknown, t0))) }
        val restarted = service(CaptureStore(context, name))
        restarted.sync { start() }
        assertEquals(unknown, restarted.unparsed.value.single().body)
    }

    // T4.40: a phone clock that was wrong for a while.

    @Test
    fun anSmsMissedAfterAClockThatWasAheadIsFoundByTheNextRescan() {
        val store = CaptureStore(context, null)
        var now = t0.plus(Duration.ofDays(1))
        val s = service(store, Templates(), AppLog.forBuild(false)) { now }
        s.sync { start() }
        // The Profile is on since the clock was ahead, too.
        profiles.setEnabled("p1", true, now)
        inbox.rows += InboxSms(1, "700717", deposit, now.plusSeconds(5).toEpochMilli())
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)
        // Set right; the receiver misses the next one.
        now = t0.plusSeconds(600)
        inbox.rows += InboxSms(2, "700717", deposit.replace("25,000,000", "7,000,000"), t0.plusSeconds(500).toEpochMilli())
        s.sync { rescan() }
        s.sync { rescan() }
        assertEquals(setOf(25_000_000L, 7_000_000L), store.pending("p1").map { it.amount }.toSet())
    }

    @Test
    fun noSmsIsReportedTwiceWhenTheClockIsSetForwardAndBack() {
        profiles.setEnabled("p1", true, t0.minus(Duration.ofDays(90)))
        val store = CaptureStore(context, null)
        var now = t0.minus(Duration.ofDays(60))
        val s = service(store, Templates(), AppLog.forBuild(false)) { now }
        s.sync { start() }
        inbox.rows += InboxSms(1, "700717", deposit, now.plusSeconds(5).toEpochMilli())
        for (at in listOf(t0, t0.plus(Duration.ofDays(400)), Instant.EPOCH, t0.plusSeconds(60))) {
            now = at
            s.sync { rescan() }
        }
        assertEquals(1, store.pending("p1").size)
        // The SMS app stores it again under a new id, e.g. from its own backup: still the same SMS.
        inbox.rows += inbox.rows.single().copy(id = 7)
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)
    }

    @Test
    fun fingerprintsAreKeptByCount() {
        val store = CaptureStore(context, null)
        for (i in 1..5) store.markSeen("f$i", t0, null)
        store.pruneSeen(3)
        assertEquals(listOf(false, false, true, true, true), (1..5).map { store.arrival("f$it", t0, 0, null) != Arrival.NEW })
    }

    /** T4.58: a custom template for a bank whose SMS has no balance. */
    private fun CaptureService.addBareTemplate() {
        val body = """{"schema_version":1,"name":"bare","sender_patterns":["700717"],"pattern":"^paid (?<amount>[\\d,]+)$","direction":{"mode":"fixed","value":"in"},"priority":5}"""
        assertEquals(TemplateSaved.Ok, runBlocking { saveCustomTemplate(body) })
    }

    @Test
    fun theSameTextTwiceWithoutABalanceIsKeptForTheUser() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.addBareTemplate()
        val sms = IncomingSms("700717", "paid 100,000", t0.plusSeconds(5))
        s.sync { onReceived(listOf(sms)) }
        s.sync { onReceived(listOf(IncomingSms(sms.sender, sms.body, t0.plusSeconds(200)))) }
        fun state() = store.pending("p1").size to s.unparsed.value.map { it.reason to it.receivedAt }
        val both = 1 to listOf(UnparsedReason.REPEATED to t0.plusSeconds(200))
        assertEquals(both, state())
        // The inbox has the two as well; they are the same ones.
        inbox.rows += InboxSms(1, "700717", sms.body, t0.plusSeconds(6).toEpochMilli())
        inbox.rows += InboxSms(2, "700717", sms.body, t0.plusSeconds(201).toEpochMilli())
        s.sync { rescan() }
        s.sync { rescan() }
        assertEquals(both, state())
        // The whole list read again leaves it: only the user can say that it is another deposit.
        s.sync { reread() }
        assertEquals(both, state())
        s.sync { reread(s.unparsed.value.single().id) }
        assertEquals(2 to emptyList<Any>(), state())
        assertEquals(t0.plusSeconds(200), store.pending("p1").last().smsTime)
    }

    @Test
    fun aSecondOneOnlyTheInboxHasIsKeptToo() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.addBareTemplate()
        // The re-scan was first with this one, the receiver a moment later.
        inbox.rows += InboxSms(1, "700717", "paid 100,000", t0.plusSeconds(5).toEpochMilli())
        s.sync { rescan() }
        s.sync { onReceived(listOf(IncomingSms("700717", "paid 100,000", t0.plusSeconds(7)))) }
        assertEquals(1 to 0, store.pending("p1").size to s.unparsed.value.size)
        inbox.rows += InboxSms(2, "700717", "paid 100,000", t0.plusSeconds(60).toEpochMilli())
        s.sync { rescan() }
        assertEquals(1 to listOf(UnparsedReason.REPEATED), store.pending("p1").size to s.unparsed.value.map { it.reason })
    }

    @Test
    fun aSecondCopyOfATextWithABalanceIsNoSecondDeposit() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        for (i in 1L..3L) {
            s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(i)))) }
            inbox.rows += InboxSms(i, "700717", deposit, t0.plusSeconds(i).toEpochMilli())
        }
        s.sync { rescan() }
        assertEquals(1 to 0, store.pending("p1").size to s.unparsed.value.size)
    }

    /** T4.58: force-stopped, and the phone's clock was back at an old date when the SMS came. */
    @Test
    fun anSmsMissedWhileTheClockWasBehindTheSwitchIsReportedWithTheNetworksTime() {
        val store = CaptureStore(context, null)
        var now = t0
        val s = service(store, Templates(), AppLog.forBuild(false)) { now }
        profiles.setEnabled("p1", false, t0)
        s.sync { start() }
        now = t0.plusSeconds(3600)
        profiles.setEnabled("p1", true, now)
        s.sync {}
        assertEquals("up to the switch the inbox is read", now.toEpochMilli().toString(), store.meta(CaptureStore.KEY_INBOX_CHECKPOINT))
        val sent = now.plusSeconds(1800)
        val old = Instant.parse("2020-01-01T00:00:00Z")
        inbox.rows += InboxSms(1, "700717", deposit, old.toEpochMilli(), sent.toEpochMilli())
        // Restored from a backup: old by the network's time too, or without one.
        inbox.rows += InboxSms(2, "700717", deposit.replace("25,000,000", "7,000,000"), old.toEpochMilli(), old.toEpochMilli())
        inbox.rows += InboxSms(3, "700717", deposit.replace("25,000,000", "8,000,000"), old.toEpochMilli())
        now = t0.plusSeconds(7200)
        service(store, Templates(), AppLog.forBuild(false)) { now }.sync { start() }
        assertEquals(listOf(25_000_000L to sent), store.pending("p1").map { it.amount to it.smsTime })
        s.sync { rescan() }
        assertEquals(1, store.pending("p1").size)
    }

    /** The target corrects the date with the phone's time, so while the clock is behind the date is the right one. */
    @Test
    fun whileTheClockIsStillBehindTheDateIsSent() {
        val store = CaptureStore(context, null)
        var now = t0
        val s = service(store, Templates(), AppLog.forBuild(false)) { now }
        s.sync { start() }
        now = Instant.parse("2020-01-01T00:00:00Z")
        inbox.rows += InboxSms(1, "700717", deposit, now.toEpochMilli(), t0.plusSeconds(60).toEpochMilli())
        s.sync { rescan() }
        assertEquals(now, store.pending("p1").single().smsTime)
    }

    // T4.44: the report's bank, and an SMS kept beside its report (REQ-APP-007).

    private val saman = Card("c2", "ck_saman", "6219********1111", "saman")

    private fun bindToSaman() {
        profiles.update("p1") { p -> p.copy(connection = p.connection!!.copy(cards = p.connection!!.cards + saman), cardBindings = listOf(CardBinding("700717", "sample-melli", listOf("ck_saman")))) }
    }

    private fun CaptureStore.answer(outcome: ReportResult.Outcome) = settle("p1", pending("p1").map { it to ReportResult(it.clientReportId, outcome, null) }, t0)

    @Test
    fun theReportNamesTheTemplatesBankAlsoAfterARestart() {
        val name = "capture-bank.db"
        context.deleteDatabase(name)
        val first = CaptureStore(context, name)
        val s = service(first)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
        first.close()
        val again = CaptureStore(context, name)
        assertEquals("melli", again.pending("p1").single().bankId)
        assertEquals("melli", again.queued().single().second.bankId)
        again.close()
        context.deleteDatabase(name)
    }

    @Test
    fun anSmsOfAnotherBankIsReportedAndKeptUntilItIsAccepted() {
        for (outcome in ReportResult.Outcome.entries) {
            bindToSaman()
            val store = CaptureStore(context, null)
            val s = service(store)
            s.sync { start() }
            s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
            val report = store.pending("p1").single()
            assertEquals("melli", report.bankId)
            assertEquals(listOf("ck_saman"), report.cardKeys)
            val kept = s.unparsed.value.single()
            assertEquals(UnparsedReason.OTHER_BANK, kept.reason)
            assertEquals(report.clientReportId, kept.reportId)
            store.answer(outcome)
            s.sync { refreshQueueSizes() }
            assertEquals(outcome.name, if (outcome == ReportResult.Outcome.REJECTED) 1 else 0, s.unparsed.value.size)
            store.close()
        }
    }

    /** The phone had no doubt and the target refuses: the SMS is there to read again once the cause is corrected (REQ-APP-007). */
    @Test
    fun aRefusedReportBringsItsSmsIntoTheList() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
        assertTrue(s.unparsed.value.isEmpty())
        val first = store.pending("p1").single().clientReportId
        s.sync { reread() }
        assertEquals("not read again while it waits", first, store.pending("p1").single().clientReportId)
        store.answer(ReportResult.Outcome.REJECTED)
        s.sync { refreshQueueSizes() }
        assertEquals(UnparsedReason.REFUSED, s.unparsed.value.single().reason)
        assertEquals(setOf("p1"), s.refused.value)

        s.sync { reread() }
        assertTrue(s.unparsed.value.isEmpty())
        val again = store.pending("p1").single()
        assertEquals(t0.plusSeconds(5), again.smsTime)
        assertTrue(again.clientReportId != first)
        store.settle("p1", listOf(again to ReportResult(again.clientReportId, ReportResult.Outcome.ACCEPTED, null)), t0.plusSeconds(60))
        s.sync { refreshQueueSizes() }
        assertTrue(s.unparsed.value.isEmpty())
        assertTrue(s.refused.value.isEmpty())
        // Accepted: nothing of the SMS stays on the phone.
        assertEquals(0, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM unparsed", null).use { it.moveToFirst(); it.getInt(0) })
    }

    /** T4.58: nothing on Home said why it stayed without «all is well». */
    @Test
    fun aRefusedReportTakenOffTheListIsDealtWith() {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)), IncomingSms("700717", deposit.replace("25,000,000", "7,000,000"), t0.plusSeconds(6)))) }
        store.answer(ReportResult.Outcome.REJECTED)
        s.sync { refreshQueueSizes() }
        s.sync { dismiss(s.unparsed.value.first()) }
        assertEquals("the other one is still there", setOf("p1"), s.refused.value)
        s.sync { dismiss(s.unparsed.value.single()) }
        assertTrue(s.refused.value.isEmpty())
    }

    @Test
    fun aRereadSendsItAgainOnlyOnceTheBindingIsRight() {
        bindToSaman()
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
        val refused = store.pending("p1").single()
        store.answer(ReportResult.Outcome.REJECTED)
        s.sync { reread() }
        assertTrue(store.pending("p1").isEmpty())
        assertEquals(1, s.unparsed.value.size)

        profiles.update("p1") { it.copy(cardBindings = listOf(CardBinding("700717", "sample-melli", listOf("ck_melli")))) }
        s.sync { reread() }
        val right = store.pending("p1").single()
        assertEquals(listOf("ck_melli"), right.cardKeys)
        assertEquals(t0.plusSeconds(5), right.smsTime)
        assertTrue(right.clientReportId != refused.clientReportId)
        assertTrue(s.unparsed.value.isEmpty())
    }

    @Test
    fun aCorrectedRereadTakesTheWrongReportOutOfTheQueue() {
        bindToSaman()
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
        profiles.update("p1") { it.copy(cardBindings = listOf(CardBinding("700717", "sample-melli", listOf("ck_melli")))) }
        s.sync { reread() }
        assertEquals(listOf(listOf("ck_melli")), store.pending("p1").map { it.cardKeys })
    }

    private val sample get() = profiles.profiles.value.single()

    /** What the target gets of the queue, with [answer] to it. */
    private fun CaptureStore.send(answer: suspend (List<TransferReport>) -> ApiResult<List<ReportResult>>) = runBlocking {
        val api = object : DeviceApi by StubDeviceApi() {
            override suspend fun submitReports(reports: List<TransferReport>) = answer(reports)
        }
        ReportSender(this@send, { SendAccess.Ready(api, sample.connection!!.deviceId, revoked = false, shopId = sample.connection!!.shop.id) }, { _, _ -> }, clock = { t0 }).flush("p1")
    }

    private fun accepted(reports: List<TransferReport>) = ApiResult.Ok(reports.map { ReportResult(it.clientReportId, ReportResult.Outcome.ACCEPTED, null) })

    /** "No deposit, delete it" and a re-read that a template ignores: neither leaves the report in the queue. */
    @Test
    fun whatIsNoDepositIsNotReportedAnyMore() {
        for (byHand in listOf(true, false)) {
            bindToSaman()
            val api = Templates()
            val store = CaptureStore(context, null)
            val s = service(store, api)
            s.sync { start() }
            s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
            // The whole request refused: nothing was taken, so it can still be held back.
            store.send { ApiResult.Error(422, "VALIDATION_FAILED", "") }
            assertEquals(1, store.pending("p1").size)
            if (byHand) {
                s.sync { dismiss(unparsed.value.single()) }
            } else {
                store.replaceTemplates(store.templates().map { it.copy(template = it.template.copy(direction = Direction.Fixed(deposit = false))) })
                api.ready = false
                s.sync { reread() }
            }
            assertTrue(s.unparsed.value.isEmpty())
            assertTrue("by hand: $byHand", store.pending("p1").isEmpty())
            assertEquals(null, s.queueSizes.value["p1"]?.takeIf { it > 0 })
            assertFalse(s.tooLate.value)
            store.send { fail("nothing to send"); accepted(it) }
            store.close()
        }
    }

    /** The report was on its way, or may have got there before: the app says so, and Activity shows the answer. */
    @Test
    fun aReportThatMayHaveArrivedIsNotCalledHeldBack() {
        bindToSaman()
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)))) }
        store.send { batch ->
            s.sync { dismiss(unparsed.value.single()) }
            accepted(batch)
        }
        assertTrue(s.tooLate.value)
        assertEquals(ReportResult.Outcome.ACCEPTED, store.sent().single().result)
        s.tooLateTold()

        // No answer came: nobody knows.
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(2000)))) }
        store.send { ApiResult.Unreachable("timeout") }
        store.send { ApiResult.Error(422, "VALIDATION_FAILED", "") }
        s.sync { dismiss(unparsed.value.single()) }
        assertTrue(s.tooLate.value)
        assertTrue(store.pending("p1").isEmpty())
        s.tooLateTold()

        // A 429 can be a batch that was cut after this report was stored (REQ-DEV-036).
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(8000)))) }
        store.send { ApiResult.Error(429, "RATE_LIMITED", "", retryAfterSec = 2) }
        s.sync { dismiss(unparsed.value.single()) }
        assertTrue(s.tooLate.value)
        s.tooLateTold()

        // Accepted while the detail was open.
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(4000)))) }
        val shown = s.unparsed.value.single()
        store.send(::accepted)
        s.sync { dismiss(shown) }
        assertTrue(s.tooLate.value)
        s.tooLateTold()

        // Refused by the target: it counts for nothing there.
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(6000)))) }
        store.answer(ReportResult.Outcome.REJECTED)
        s.sync { dismiss(unparsed.value.single()) }
        assertFalse(s.tooLate.value)
    }

    @Test
    fun aStoreFromBeforeTheBankKeepsItsQueueAndItsUnparsedList() {
        val name = "capture-v3.db"
        context.deleteDatabase(name)
        val old = CaptureStore(context, name)
        val s = service(old)
        s.sync { start() }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(5)), IncomingSms("700717", unknown, t0.plusSeconds(6)))) }
        // As version 3 made the two tables.
        for ((table, columns) in listOf(
            "outgoing" to "client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, card_keys TEXT NOT NULL, amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, reference TEXT, created_at INTEGER NOT NULL",
            "unparsed" to "id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, sender TEXT NOT NULL, body TEXT NOT NULL, received_at INTEGER NOT NULL, reason TEXT NOT NULL, template_name TEXT, templates_tried TEXT NOT NULL",
        )) {
            val names = columns.split(", ").joinToString(", ") { it.substringBefore(' ') }
            old.writableDatabase.execSQL("ALTER TABLE $table RENAME TO old_$table")
            old.writableDatabase.execSQL("CREATE TABLE $table ($columns)")
            old.writableDatabase.execSQL("INSERT INTO $table SELECT $names FROM old_$table")
            old.writableDatabase.execSQL("DROP TABLE old_$table")
        }
        old.writableDatabase.execSQL("CREATE TABLE old_seen AS SELECT fingerprint, received_at FROM seen")
        old.writableDatabase.execSQL("DROP TABLE seen")
        old.writableDatabase.execSQL("ALTER TABLE old_seen RENAME TO seen")
        old.writableDatabase.version = 3
        old.close()
        val new = CaptureStore(context, name)
        // Received before the update, read in the inbox after it: the same one.
        val fp = CaptureService.fingerprint(IncomingSms("700717", deposit, t0))
        assertEquals(listOf(Arrival.KNOWN, Arrival.KNOWN, Arrival.REPEATED), listOf(1L, 1L, 2L).map { new.arrival(fp, t0.plusSeconds(5), 1000, it) })
        assertEquals(listOf(25_000_000L to null), new.pending("p1").map { it.amount to it.bankId })
        assertEquals(listOf(unknown to null), new.unparsed().map { it.body to it.reportId })
        new.close()
        context.deleteDatabase(name)
    }

    @Test
    fun aCustomTemplateIsStoredOnlyWhenItIsRightAndItsNameIsFree() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        fun body(units: Int) = """{"schema_version":1,"name":"mine","sender_patterns":["1000"],"pattern":"^${"x".repeat(units - 13)}(?<amount>.+)$","direction":{"mode":"fixed","value":"in"},"priority":10}"""
        assertEquals(TemplateSaved.Ok, s.saveCustomTemplate(body(2_000 - 3)))
        assertEquals(listOf("mine"), store.templates().filter { it.custom }.map { it.name })
        val refused = s.saveCustomTemplate(body(2_100).replace("mine", "long")) as TemplateSaved.Invalid
        assertEquals(TemplateSchema.Code.TOO_LONG, refused.errors.single().code)
        assertEquals(listOf("mine"), store.templates().filter { it.custom }.map { it.name })

        // Two with one name can't be told apart.
        s.sync { refreshTemplates() }
        assertEquals(TemplateSaved.NameTaken, s.saveCustomTemplate(body(100)))
        assertEquals(TemplateSaved.NameTaken, s.saveCustomTemplate(body(100).replace("mine", "sample-melli"), replacing = "sample-melli"))
        assertEquals(TemplateSaved.Ok, s.saveCustomTemplate(body(100), replacing = "mine"))
        assertEquals(listOf(null to 102), store.templates().filter { it.custom }.map { it.bankId to it.template.pattern.length })

        profiles.update("p1") { it.copy(cardBindings = it.cardBindings + CardBinding("1000", "custom/mine", listOf("ck_melli"))) }
        assertEquals(TemplateDeleted.InUse(listOf("p")), s.deleteCustomTemplate("mine"))
        profiles.update("p1") { it.copy(cardBindings = it.cardBindings.dropLast(1)) }
        assertEquals(TemplateDeleted.Ok, s.deleteCustomTemplate("mine"))
        s.deleteCustomTemplate("sample-melli")
        assertEquals(listOf("sample-melli"), store.templates().map { it.name })
    }

    /** Asancart can publish a template with a name that the user has taken. */
    @Test
    fun anOfficialTemplateWithACustomOnesNameLeavesItAsItIs() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        fun body(unit: String) = """{"schema_version":1,"name":"sample-melli","sender_patterns":["1000"],"pattern":"^paid (?<amount>\\d+)$","direction":{"mode":"fixed","value":"in"},"amount_unit":"$unit","priority":50}"""
        assertEquals(TemplateSaved.Ok, s.saveCustomTemplate(body("rial")))
        profiles.update("p1") { it.copy(cardBindings = it.cardBindings + CardBinding("1000", "custom/sample-melli", listOf("ck_melli"))) }
        s.sync { refreshTemplates() }
        assertEquals(listOf("sample/1", "custom/sample-melli"), store.templates().map { it.id })
        assertEquals("its Card Binding is still right", emptyMap<CardBinding, Any>(), BindingRules.repairs(profiles.profiles.value.single(), store.templates()).filterKeys { it.sender == "1000" })

        assertEquals(TemplateSaved.Ok, s.saveCustomTemplate(body("toman"), replacing = "sample-melli"))
        s.sync { onReceived(listOf(IncomingSms("1000", "paid 500", t0), IncomingSms("700717", deposit, t0))) }
        assertEquals(setOf(5_000L, 25_000_000L), store.pending("p1").map { it.amount }.toSet())
        assertEquals(TemplateDeleted.InUse(listOf("p")), s.deleteCustomTemplate("sample-melli"))
        profiles.update("p1") { it.copy(cardBindings = it.cardBindings.dropLast(1)) }
        assertEquals(TemplateDeleted.Ok, s.deleteCustomTemplate("sample-melli"))
        assertEquals(listOf("sample/1"), store.templates().map { it.id })
    }

    /** Each of these takes java.util.regex hours, and on Android nothing can stop it: no SMS after it would be read. */
    @Test(timeout = 60_000)
    fun noTemplateHoldsUpTheSmsAfterIt() = runBlocking<Unit> {
        val file = "slow.db"
        val sms = "\u0628\u0627\u0646\u06A9 \u0645\u0644\u06CC\n\u0627\u0646\u062A\u0642\u0627\u0644: 1,250,000 \u0631\u06CC\u0627\u0644 \u0628\u0647 \u062D\u0633\u0627\u0628 0302***9007\n\u0645\u0627\u0646\u062F\u0647: 48,730,250\n1405/10/10 12:31\n993218841726\n096444"
        val any = "[\\\\s\\\\S]*"
        val pattern = "^$any\\\\d+$any(?<amount>[\\\\d,]+)$any\\\\d+$any\\\\d+$any\\\\d+$any\\\\d+${any}X$"
        fun body(pattern: String) = """{"schema_version":1,"name":"mine","sender_patterns":["700717"],"pattern":"$pattern","direction":{"mode":"fixed","value":"in"},"priority":5}"""
        val store = CaptureStore(context, file)
        val s = service(store)
        s.sync { start() }
        assertEquals(TemplateSaved.Ok, s.saveCustomTemplate(body(pattern)))
        s.sync { onReceived(listOf(IncomingSms("700717", sms, t0.plusSeconds(10)))) }
        s.sync { onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(15)))) }
        assertEquals(1, store.pendingCount("p1"))
        assertEquals(UnparsedReason.NO_TEMPLATE_MATCHED, store.unparsed().single().reason)
        store.close()

        // The next start reads the inbox again, and a template can go at any time.
        inbox.rows += InboxSms(1, "700717", sms, t0.plusSeconds(10).toEpochMilli())
        inbox.rows += InboxSms(2, "700717", deposit.replace("25,000,000", "26,000,000"), t0.plusSeconds(20).toEpochMilli())
        val after = CaptureStore(context, file)
        val again = service(after)
        again.sync { start() }
        assertEquals(2, after.pendingCount("p1"))
        assertEquals(TemplateDeleted.Ok, again.deleteCustomTemplate("mine"))

        // One that can't be read in a short time on any SMS isn't stored; from elsewhere it is left out.
        val large = body("^(?<amount>\\\\d+)(?:(?:[ab]{100}){100})?$")
        assertEquals(TemplateSaved.TooSlow, again.saveCustomTemplate(large))
        val t = (TemplateSchema.parse(large) as TemplateSchema.Result.Valid).template
        after.replaceTemplates(after.templates() + StoredTemplate("custom/mine", null, 1, true, t))
        again.sync { onReceived(listOf(IncomingSms("700717", "x", t0.plusSeconds(25)), IncomingSms("700717", deposit.replace("25,000,000", "27,000,000"), t0.plusSeconds(26)))) }
        assertEquals(3, after.pendingCount("p1"))
        assertEquals(UnparsedReason.TEMPLATE_TOO_SLOW to "mine", after.unparsed().first { it.body == "x" }.let { it.reason to it.templateName })
    }

    /** The first start after a month, with a template that takes as long as one may on every SMS. */
    @Test(timeout = 60_000)
    fun aNewSmsGoesBeforeTheRestOfALongRescanOrReread() = runBlocking<Unit> {
        val store = CaptureStore(context, null)
        val s = service(store)
        s.sync { start() }
        val slow = """{"schema_version":1,"name":"slow","sender_patterns":["700717"],"pattern":"^[\\s\\S]*${"(?=[\\\\s\\\\S]*1)".repeat(20)}(?<amount>X)$","direction":{"mode":"fixed","value":"in"},"priority":5}"""
        assertEquals("no SMS to try it on", TemplateSaved.Ok, s.saveCustomTemplate(slow))
        repeat(40) { inbox.rows += InboxSms(it + 1L, "700717", "$it-" + "1".repeat(990), t0.plusSeconds(it + 1L).toEpochMilli()) }
        val rescan = s.rescan()
        s.onReceived(listOf(IncomingSms("700717", deposit, t0.plusSeconds(100)))).join()
        assertEquals(1, store.pendingCount("p1"))
        assertTrue("the re-scan goes on", rescan.isActive && store.unparsed().size < 40)
        s.idle()
        assertEquals(List(40) { UnparsedReason.TEMPLATE_TOO_SLOW }, store.unparsed().map { it.reason })

        // Reading the list again: a new SMS, and a template or an SMS that the user deletes, don't wait either.
        val reread = s.reread()
        s.onReceived(listOf(IncomingSms("700717", deposit.replace("25,000,000", "26,000,000"), t0.plusSeconds(200)))).join()
        assertEquals(2, store.pendingCount("p1"))
        val last = store.unparsed().minBy { it.receivedAt }
        s.dismiss(last).join()
        assertEquals(TemplateDeleted.Ok, s.deleteCustomTemplate("slow"))
        assertTrue(reread.isActive)
        s.idle()
        assertEquals("what was taken off the list doesn't come back", 39, store.unparsed().size)
        assertEquals("without the template", UnparsedReason.NO_TEMPLATE_MATCHED, store.unparsed().minBy { it.receivedAt }.reason)
    }

    /** REQ-APP-003: a bank's new layout reaches the phone without anyone asking for it. */
    @Test
    fun officialTemplatesRefreshByThemselvesOnceADay() {
        val store = CaptureStore(context, null)
        var now = t0
        var calls = 0
        var up = true
        val api = object : DeviceApi by StubDeviceApi() {
            override suspend fun parserTemplates(since: Instant?): ApiResult<ParserTemplatesResponse> {
                calls++
                return if (up) Templates().parserTemplates(since) else ApiResult.Unreachable("x")
            }
        }
        val s = service(store, api, AppLog.forBuild(false)) { now }
        s.sync { start() }
        assertEquals(1, calls)
        assertEquals(TemplatesCheck(t0), s.templatesCheck.value)
        now = t0.plusSeconds(23 * 3600)
        s.sync { refreshTemplatesIfDue() }
        assertEquals(1, calls)
        now = t0.plusSeconds(24 * 3600)
        up = false
        s.sync { refreshTemplatesIfDue(); refreshTemplatesIfDue() }
        assertEquals("tried once", 2, calls)
        assertEquals(TemplatesCheck(t0, failed = true), s.templatesCheck.value)
        assertEquals("what the phone had stays", 1, store.templates().size)
        up = true
        now = now.plusSeconds(3600)
        s.sync { refreshTemplatesIfDue() }
        assertEquals(3, calls)
        assertEquals(TemplatesCheck(now), s.templatesCheck.value)

        // Another start of the app: not again before the day is over, or when the clock was set back.
        val again = service(store, api, AppLog.forBuild(false)) { now }
        again.sync { start() }
        assertEquals(3, calls)
        assertEquals(TemplatesCheck(now), again.templatesCheck.value)
        now = t0
        again.sync { refreshTemplatesIfDue() }
        assertEquals(4, calls)
    }

    @Test
    fun theInboxForSetupIsTheLastThirtyDaysNewestFirst() = runBlocking<Unit> {
        val s = service()
        inbox.rows += InboxSms(1, "a", "old", t0.minus(Duration.ofDays(31)).toEpochMilli())
        inbox.rows += InboxSms(2, "a", "x", t0.minusSeconds(60).toEpochMilli())
        inbox.rows += InboxSms(3, "a", "y", t0.minusSeconds(30).toEpochMilli())
        assertEquals(listOf("y", "x"), s.recentInbox()!!.map { it.body })
        inbox.closed = true
        assertNull(s.recentInbox())
    }
}
