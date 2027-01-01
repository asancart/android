package io.github.asancart.android.capture

import io.github.asancart.android.core.capture.CaptureDecision
import io.github.asancart.android.core.capture.SmsProcessor
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.ApiResult
import io.github.asancart.android.core.deviceapi.DeviceApi
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.profile.CardBinding
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.ProfileRepository
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.core.sms.IncomingSms
import io.github.asancart.android.core.sms.Normalizer
import io.github.asancart.android.core.template.DefaultTemplateEngine
import io.github.asancart.android.core.template.PortableRegex
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.core.template.TemplateSync
import io.github.asancart.android.log.AppLog
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

/**
 * SMS capture on the phone (REQ-APP-010..017). Every SMS, from the receiver or the inbox re-scan,
 * goes through the same [SmsProcessor] once: DEPOSIT → the Profile's outgoing queue, IGNORED →
 * dropped, anything else → the unparsed list. All work runs on one thread, in arrival order; a re-scan and a
 * re-read of many SMS let what arrives meanwhile go first.
 *
 * Logs carry ids, template names, reasons and counts only: never SMS text, amounts or balances
 * (REQ-OPS-011).
 */
class CaptureService(
    private val store: CaptureStore,
    private val profiles: ProfileRepository,
    private val inbox: InboxSource,
    private val deviceApi: DeviceApi,
    private val log: AppLog,
    private val processor: SmsProcessor = SmsProcessor(DefaultTemplateEngine { log.warn("template_too_slow", "template" to it) }),
    private val clock: () -> Instant = Instant::now,
) {
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "asancart-capture") }.asCoroutineDispatcher()

    /**
     * A failure in one job is logged, not thrown: an uncaught one would kill the app, and the same
     * SMS would kill it again on every start's re-scan. The SMS is not marked seen, so a fixed
     * app or template set handles it later.
     */
    private val onFailure = CoroutineExceptionHandler { _, e -> log.error("capture_failed", e) }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + onFailure)

    /** For what never ends; [idle] waits for the jobs of [scope]. */
    private val watching = CoroutineScope(SupervisorJob() + dispatcher + onFailure)

    /** One re-scan at a time. */
    private val rescanning = Mutex()

    private val unparsedState = MutableStateFlow<List<UnparsedSms>>(emptyList())
    private val queueState = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** The unparsed list, newest first (REQ-APP-015). */
    val unparsed: StateFlow<List<UnparsedSms>> = unparsedState.asStateFlow()

    /** Pending Transfer Reports per Profile id (REQ-APP-014). */
    val queueSizes: StateFlow<Map<String, Int>> = queueState.asStateFlow()

    private val templatesState = MutableStateFlow<List<StoredTemplate>>(emptyList())

    /** The Parser Templates on the phone, official ones first (REQ-APP-003). */
    val templates: StateFlow<List<StoredTemplate>> = templatesState.asStateFlow()

    private val checkState = MutableStateFlow(TemplatesCheck())

    /** How the last refresh of the official templates went (T4.51). */
    val templatesCheck: StateFlow<TemplatesCheck> = checkState.asStateFlow()

    /** When a refresh was last tried, whatever came of it. */
    private var templatesTriedAt: Instant? = null

    private val loadedState = MutableStateFlow<List<StoredTemplate>?>(null)

    /** As [templates], and null until they were read from the store after a start. */
    val loadedTemplates: StateFlow<List<StoredTemplate>?> = loadedState.asStateFlow()

    private val refusedState = MutableStateFlow<Set<String>>(emptySet())

    /** The Profiles whose last answered report was refused. */
    val refused: StateFlow<Set<String>> = refusedState.asStateFlow()

    /** Called after a Transfer Report was queued, so sending starts at once (T4.4, REQ-APP-013). */
    @Volatile
    var onQueued: () -> Unit = {}

    /**
     * Runs a write that queues Transfer Reports; sending makes sure first that the app will be woken to
     * send them, so a process that ends right after the write leaves no report waiting (T4.4).
     */
    @Volatile
    var queueing: (write: () -> Unit) -> Unit = { it() }

    /**
     * App start: templates if there are none yet, then the inbox re-scan (REQ-APP-011), then new templates
     * if it is time for them (REQ-APP-003).
     */
    fun start(): Job {
        val job = scope.launch {
            dropOrphans()
            noteShops()
            checkState.update { it.copy(at = checkedAt()) }
            publish()
            if (store.templates().none { !it.custom }) refreshTemplatesNow()
            rescanNow()
            refreshIfDue()
        }
        watching.launch {
            // Another Shop: what waits for the first one comes into the unparsed list, or leaves it again.
            profiles.profiles.map { list -> list.associate { it.id to it.connection?.shop?.id } }.distinctUntilChanged().drop(1).collect { scope.launch { publish() } }
        }
        watching.launch {
            var on: Set<Pair<String, Instant>>? = null
            profiles.profiles.collect { list ->
                val now = list.filter { it.enabled }.mapNotNull { p -> p.enabledAt?.let { p.id to it } }.toSet()
                val before = on
                on = now
                if (before != null && (now - before).isNotEmpty()) scope.launch { rescanNow(switchedOn = true) }
            }
        }
        return job
    }

    /** What is there from before version 8 has no Shop noted: it is the one the Profile has now. */
    private fun noteShops() = try {
        for (p in profiles.profiles.value) p.connection?.let { store.noteShop(p.id, it.shop) }
    } catch (e: RuntimeException) {
        // A full disk. It is tried again before each send, and a Pair waits for it.
        log.error("shops_not_noted", e)
    }

    /**
     * The process can end after a removal is stored and before [forgetProfile] ran (REQ-APP-040, T4.55). A Profile
     * that is only missing wasn't removed: the file it was in couldn't be read, and its reports are still wanted.
     */
    private fun dropOrphans() = try {
        val missing = store.profileIds() - profiles.profiles.value.map { it.id }.toSet()
        for (id in missing intersect profiles.removed) delete(id)
        val kept = (missing - profiles.removed).size
        if (kept > 0) log.warn("data_without_profile", "profiles" to kept)
        dropSetAside()
    } catch (e: RuntimeException) {
        // A full disk refuses the delete. The re-scan goes on; the next start tries again.
        log.error("orphans_not_deleted", e)
    }

    /**
     * A Profile file that couldn't be read is the only trace of whom a waiting deposit is for. It goes when nothing
     * waits for a Profile that isn't here, and one that is here is paired and works: the lost ones were set up anew.
     */
    private fun dropSetAside() {
        val here = profiles.profiles.value
        if (here.none { it.paired && !it.revoked } || (store.waitingProfileIds() - here.map { it.id }.toSet()).isNotEmpty()) return
        if (profiles.deleteSetAside()) log.info("unreadable_profiles_deleted")
    }

    private fun delete(profileId: String) {
        store.deleteProfileData(profileId)
        log.info("profile_data_deleted", "profile_id" to profileId)
    }

    /** From [SmsReceiver] (REQ-APP-010). */
    fun onReceived(messages: List<IncomingSms>): Job = scope.launch {
        var queued = false
        for (sms in messages) if (handleOnce(sms) == Handled.QUEUED) queued = true
        publish()
        if (queued) onQueued()
    }

    fun rescan(): Job = scope.launch { rescanNow() }

    /**
     * REQ-APP-015 re-read, on the user's request only: refresh the templates, then evaluate one
     * unparsed SMS ([id]) or the whole list again. One that may be a copy ([UnparsedReason.REPEATED]) only by
     * itself: the user has to say of each that it is another deposit.
     */
    fun reread(id: String? = null): Job = scope.launch {
        refreshTemplatesNow()
        val ids = store.unparsed().filter { if (id == null) it.reason != UnparsedReason.REPEATED else it.id == id }.map { it.id }
        var queued = false
        for (entry in ids) {
            yield()
            // As it is now: the user may have taken it off the list, changed a template or a Profile.
            val u = store.unparsed().firstOrNull { it.id == entry } ?: continue
            val templates = store.templates()
            val all = capturing()
            // It came for another Shop than the one it would be read for now. By the Profile it is read with, which may
            // have been paired again since the list was read.
            if (u.shop != null && all.shop(u.profileId)?.id.let { it != null && it != u.shop!!.id }) continue
            if (all.none { it.id == u.profileId }) continue
            when (val d = processor.reread(u.sms, u.profileId, all, templates)) {
                is CaptureDecision.Report -> {
                    if (u.reportId != null && d.doubt != null) {
                        // Reported once with this doubt; again would only repeat it (REQ-APP-007).
                        store.insertUnparsed(u.copy(reason = d.doubt!!, templateName = d.templateName, templatesTried = d.templatesTried))
                        log.info("unparsed_reread", "result" to "unparsed", "reason" to d.doubt)
                        continue
                    }
                    // Together: a report queued while its unparsed entry stays could be queued twice.
                    queueing {
                        store.inTransaction {
                            u.reportId?.let(store::withdraw)
                            store.enqueue(d.profileId, d.report, clock(), all.shop(d.profileId))
                            store.insertUnparsed(u.reported(d))
                        }
                    }
                    log.info("unparsed_reread", "result" to "report", "profile_id" to d.profileId, "template" to d.templateName)
                    queued = true
                }
                is CaptureDecision.Ignored -> {
                    drop(u)
                    log.info("unparsed_reread", "result" to "ignored", "template" to d.templateName)
                }
                is CaptureDecision.Unparsed -> {
                    store.insertUnparsed(u.copy(reason = d.reason, templateName = d.templateName, templatesTried = d.templatesTried))
                    log.info("unparsed_reread", "result" to "unparsed", "reason" to d.reason)
                }
            }
        }
        publish()
        if (queued) onQueued()
    }

    /**
     * Stores a custom Parser Template made on the phone (DEC-014) from its schema v1 [body]; one with
     * errors (REQ-DEV-043) is refused and not stored. [replacing]: the name of the custom template being
     * edited, which keeps it. A new one can't have the name of another, which the user could not tell from it. An
     * official one that arrives later with the name doesn't close the custom one: each stays what it is
     * ([StoredTemplate.ref]).
     */
    suspend fun saveCustomTemplate(body: String, replacing: String? = null): TemplateSaved = withContext(dispatcher) {
        val template = when (val r = TemplateSchema.parse(body)) {
            is TemplateSchema.Result.Valid -> r.template
            is TemplateSchema.Result.Invalid -> return@withContext TemplateSaved.Invalid(r.errors)
        }
        // Never run on any SMS: the editor's trial had none to find it out on.
        if (PortableRegex.compile(template.pattern, template.flags).size == null) return@withContext TemplateSaved.TooSlow
        val all = store.templates()
        if (all.any { it.name == template.name } && !(template.name == replacing && all.any { it.custom && it.name == replacing })) return@withContext TemplateSaved.NameTaken
        val new = StoredTemplate(StoredTemplate.customId(template.name), bankId = null, version = 1, custom = true, template = template)
        val at = all.indexOfFirst { it.id == new.id }
        if (!stored(if (at < 0) all + new else all.toMutableList().also { it[at] = new })) return@withContext TemplateSaved.NotStored
        log.info("custom_template_saved", "template" to template.name, "new" to (at < 0))
        TemplateSaved.Ok
    }

    /** Deletes the custom template [name], unless a Card Binding was set up with it: that one would read nothing any more. */
    suspend fun deleteCustomTemplate(name: String): TemplateDeleted = withContext(dispatcher) {
        val users = profiles.profiles.value.filter { p -> p.cardBindings.any { it.templateName == StoredTemplate.customId(name) } }
        if (users.isNotEmpty()) return@withContext TemplateDeleted.InUse(users.map { it.name })
        if (!stored(store.templates().filterNot { it.custom && it.name == name })) return@withContext TemplateDeleted.NotStored
        log.info("custom_template_deleted", "template" to name)
        TemplateDeleted.Ok
    }

    private fun stored(templates: List<StoredTemplate>): Boolean = try {
        store.replaceTemplates(templates)
        publish()
        true
    } catch (e: RuntimeException) {
        // SQLite's own message holds no value.
        log.error("templates_not_stored", e)
        false
    }

    /** What a report for [sms] would be if [binding] were the only one; stores and sends nothing (REQ-APP-025). */
    fun preview(sms: IncomingSms, profile: Profile, binding: CardBinding): CaptureDecision? = processor.preview(sms, profile, binding, templates.value)

    /** The last 30 days of the inbox, newest first; null when it can't be read. */
    suspend fun recentInbox(): List<IncomingSms>? = withContext(Dispatchers.IO) {
        if (inbox.lastId() == null) return@withContext null
        inbox.readSince(InboxMark(clock().minus(RECENT).toEpochMilli(), lastId = null)).asReversed().map { IncomingSms(it.address, it.body, Instant.ofEpochMilli(it.dateMillis)) }
    }

    /** Fetches new official Parser Templates (REQ-DEV-004), for Card Binding setup. */
    fun refreshTemplates(): Job = scope.launch {
        refreshTemplatesNow()
        publish()
    }

    /**
     * REQ-APP-003: new official templates by themselves, once a day. Asked whenever the app wakes: at its
     * start, when it is opened, and in each send job.
     */
    fun refreshTemplatesIfDue(): Job = scope.launch {
        if (refreshIfDue()) publish()
    }

    /** «واریز نیست، حذفش کن»: the user says it isn't a deposit. */
    fun dismiss(u: UnparsedSms): Job = scope.launch {
        drop(u)
        publish()
    }

    private val tooLateState = MutableStateFlow(false)

    /** An SMS the user took off the list had a report that may have reached the target before (REQ-APP-015): to be told once. */
    val tooLate: StateFlow<Boolean> = tooLateState.asStateFlow()

    fun tooLateTold() {
        tooLateState.value = false
    }

    /** No deposit after all: the SMS goes, and with it the report it still has in the queue (REQ-APP-007). */
    private fun drop(u: UnparsedSms) {
        val late = store.inTransaction {
            store.deleteUnparsed(u.id)
            u.reportId?.let(store::recall) ?: false
        }
        if (u.reportId != null) log.info("report_recalled", "profile_id" to u.profileId, "result" to if (late) "too_late" else "held_back")
        if (late) tooLateState.value = true
    }

    /** A removed Profile: its queue and unparsed SMS go (REQ-APP-040). */
    fun forgetProfile(profileId: String): Job = scope.launch {
        delete(profileId)
        publish()
    }

    /** The Profile's queued Transfer Reports, oldest first. */
    fun pending(profileId: String): List<TransferReport> = store.pending(profileId)

    /** Pending counts again, after the queue sent some (T4.4). */
    fun refreshQueueSizes(): Job = scope.launch { publish() }

    /** Waits until everything started before this call is done. */
    suspend fun idle() {
        // First what [watching] starts for a change that was just made.
        withContext(dispatcher) {}
        scope.coroutineContext.job.children.toList().joinAll()
    }

    private suspend fun refreshIfDue(): Boolean {
        val now = clock()
        // One in the future: the phone's clock was set back since.
        fun older(at: Instant?, than: Duration) = at == null || at.isAfter(now) || Duration.between(at, now) >= than
        if (checkState.value.running || !older(checkState.value.at, TEMPLATES_EVERY) || !older(templatesTriedAt, TEMPLATES_RETRY)) return false
        refreshTemplatesNow()
        return true
    }

    private suspend fun refreshTemplatesNow() {
        templatesTriedAt = clock()
        checkState.update { it.copy(running = true) }
        var done = false
        try {
            done = fetchTemplates()
        } finally {
            if (done) store.setMeta(CaptureStore.KEY_TEMPLATES_CHECKED, clock().toEpochMilli().toString())
            checkState.value = TemplatesCheck(checkedAt(), running = false, failed = !done)
        }
    }

    private fun checkedAt(): Instant? = store.meta(CaptureStore.KEY_TEMPLATES_CHECKED)?.toLongOrNull()?.let(Instant::ofEpochMilli)

    /** False: no answer that could be used. */
    private suspend fun fetchTemplates(): Boolean {
        val since = store.meta(CaptureStore.KEY_TEMPLATES_SINCE)?.let(Instant::parse)
        when (val r = deviceApi.parserTemplates(since)) {
            is ApiResult.Ok -> {
                val applied = TemplateSync.apply(store.templates(), r.value)
                store.replaceTemplates(applied.templates)
                store.setMeta(CaptureStore.KEY_TEMPLATES_SINCE, applied.since.toString())
                log.info("templates_refreshed", "items" to r.value.items.size, "stored" to applied.templates.size, "rejected" to applied.rejected.size)
                return true
            }
            is ApiResult.Error -> log.warn("templates_refresh_failed", "http" to r.httpStatus, "code" to r.code)
            is ApiResult.Unreachable -> log.warn("templates_refresh_failed", "reason" to "unreachable")
            // Parser Templates take no credential (REQ-DEV-004); only a DeviceApi that asks for one gets here.
            ApiResult.NoCredential -> log.warn("templates_refresh_failed", "reason" to "no_credential")
        }
        return false
    }

    /**
     * An SMS that arrives meanwhile goes first, and so does what the user does: after each row the thread is free
     * for what waits. A long inbox and slow templates hold up a new deposit by one SMS at most (T4.51).
     *
     * [switchedOn]: a Profile was turned on just now. Everything in the inbox is from before, whatever its date,
     * and what comes later has a higher row id: so an SMS with an early date is known as one that came while the
     * phone's clock was behind ([received]).
     */
    private suspend fun rescanNow(switchedOn: Boolean = false) = rescanning.withLock {
        val now = clock()
        val checkpoint = store.meta(CaptureStore.KEY_INBOX_CHECKPOINT)?.toLongOrNull()
        if (checkpoint == null) {
            // First start: SMS from before the app was installed are history, not deposits to report.
            inbox.lastId()?.let { store.setMeta(CaptureStore.KEY_INBOX_LAST_ID, it.toString()) }
            store.setMeta(CaptureStore.KEY_INBOX_CHECKPOINT, now.toEpochMilli().toString())
            return@withLock
        }
        // Before the rows are read, so one that comes in between is read the next time.
        val lastId = inbox.lastId()
        val rows = inbox.readSince(InboxMark(checkpoint, store.meta(CaptureStore.KEY_INBOX_LAST_ID)?.toLongOrNull()))
        var handled = 0
        var queued = false
        for (row in rows) {
            yield()
            val h = handleOnce(IncomingSms(row.address, row.body, received(row, checkpoint, now)), Instant.ofEpochMilli(row.dateMillis), row.id)
            if (h != Handled.SEEN) handled++
            if (h == Handled.QUEUED) queued = true
        }
        // Never back: a clock set back would bring SMS handled long ago in again.
        val upTo = maxOf(checkpoint, rows.maxOfOrNull { it.dateMillis } ?: checkpoint, if (switchedOn && lastId != null) now.toEpochMilli() else checkpoint)
        if (upTo != checkpoint) store.setMeta(CaptureStore.KEY_INBOX_CHECKPOINT, upTo.toString())
        if (lastId != null) store.setMeta(CaptureStore.KEY_INBOX_LAST_ID, maxOf(lastId, rows.maxOfOrNull { it.id } ?: 0).toString())
        store.pruneSeen()
        if (rows.isNotEmpty()) log.info("inbox_rescan", "rows" to rows.size, "handled" to handled)
        publish()
        if (queued) onQueued()
    }

    /**
     * When [row] came. An SMS that is new in the inbox with a date from before the [checkpoint] came while the
     * phone's clock was behind. The network's own time is taken for it when that is later than the checkpoint:
     * else a Profile turned on since would drop it as an old one, or it would be reported with a time that fits
     * no Session (T4.58). SMS restored from a backup have an old time there too and stay old. While the clock is
     * still behind, the date stays: the target corrects it with the phone's time (REQ-MATCH-041).
     */
    private fun received(row: InboxSms, checkpoint: Long, now: Instant): Instant {
        val behind = row.dateMillis <= checkpoint && row.sentMillis > checkpoint && row.sentMillis <= now.toEpochMilli()
        return Instant.ofEpochMilli(if (behind) row.sentMillis else row.dateMillis)
    }

    /** This entry, kept beside the report [d] that went out for it. */
    private fun UnparsedSms.reported(d: CaptureDecision.Report) =
        copy(reason = d.doubt ?: UnparsedReason.REFUSED, templateName = d.templateName, templatesTried = d.templatesTried, reportId = d.report.clientReportId)

    private enum class Handled { SEEN, DONE, QUEUED }

    /**
     * Handles [sms] unless the receiver or an earlier re-scan already did ([Handled.SEEN]). [date]: its time by the
     * phone's clock; [inboxId]: its row, null from the receiver.
     */
    private fun handleOnce(sms: IncomingSms, date: Instant = sms.receivedAt, inboxId: Long? = null): Handled {
        val fp = fingerprint(sms)
        val arrival = store.arrival(fp, date, SAME_SMS_WINDOW.toMillis(), inboxId)
        if (arrival == Arrival.KNOWN) return Handled.SEEN
        val templates = store.templates()
        // The Shop goes with the Profile as it was read: it may be paired with another one at this moment.
        val all = capturing()
        val read = processor.process(sms, all, templates)
        val decisions = if (arrival == Arrival.REPEATED) read.mapNotNull { processor.repeated(sms, it) } else read
        if (arrival == Arrival.REPEATED && decisions.size < read.size) log.info("sms_repeated", "dropped" to read.size - decisions.size)
        // One transaction: a crash before the SMS is marked seen leaves no queued report either, so
        // the next re-scan (REQ-APP-011) queues it once, not again under a new client_report_id.
        val write = {
            store.inTransaction {
                for (d in decisions) {
                    fun kept(reason: UnparsedReason, template: String?, tried: List<String>) =
                        UnparsedSms(UUID.randomUUID().toString(), d.profileId, sms.sender, sms.body, sms.receivedAt, reason, template, tried, shop = all.shop(d.profileId))
                    when (d) {
                        is CaptureDecision.Report -> {
                            store.enqueue(d.profileId, d.report, clock(), all.shop(d.profileId))
                            store.insertUnparsed(kept(d.doubt ?: UnparsedReason.REFUSED, d.templateName, d.templatesTried).reported(d))
                        }
                        is CaptureDecision.Ignored -> Unit
                        is CaptureDecision.Unparsed -> store.insertUnparsed(kept(d.reason, d.templateName, d.templatesTried))
                    }
                }
                store.markSeen(fp, date, inboxId)
                // REQ-APP-029 "time since last SMS": an SMS on one of the Profile's bound senders.
                for (d in decisions) store.setLastSmsAt(d.profileId, sms.receivedAt)
            }
        }
        val reports = decisions.any { it is CaptureDecision.Report }
        if (reports) queueing(write) else write()
        for (d in decisions) {
            when (d) {
                is CaptureDecision.Report -> log.info("report_queued", "profile_id" to d.profileId, "template" to d.templateName, "doubt" to d.doubt)
                is CaptureDecision.Ignored -> log.info("sms_ignored", "profile_id" to d.profileId, "template" to d.templateName)
                is CaptureDecision.Unparsed -> log.info("sms_unparsed", "profile_id" to d.profileId, "reason" to d.reason)
            }
        }
        return if (reports) Handled.QUEUED else Handled.DONE
    }

    /**
     * The Profiles, for the check that an SMS came after the switch was turned on. One turned on while the
     * clock was ahead has a time that is still to come; it is on, and no SMS is dropped for it (T4.40).
     */
    private fun capturing(): List<Profile> {
        val now = clock()
        return profiles.profiles.value.map { if (it.enabledAt?.isAfter(now) == true) it.copy(enabledAt = null) else it }
    }

    private fun List<Profile>.shop(profileId: String): ShopRef? = firstOrNull { it.id == profileId }?.connection?.shop

    private val waitingState = MutableStateFlow<Map<String, List<Pair<String, Int>>>>(emptyMap())

    /** By Profile id: the Shops that reports wait for, with their number; also those the Profile isn't paired with any more. */
    val waiting: StateFlow<Map<String, List<Pair<String, Int>>>> = waitingState.asStateFlow()

    private fun publish() {
        waitingState.value = store.waitingByShop()
        store.templates().let {
            templatesState.value = it
            loadedState.value = it
        }
        unparsedState.value = store.unparsed()
        queueState.value = store.pendingCounts()
        refusedState.value = store.lastRefused()
    }

    companion object {
        /** The receiver's time and the inbox's stored time of one SMS differ by seconds at most. */
        val SAME_SMS_WINDOW: Duration = Duration.ofMinutes(15)

        private val RECENT: Duration = Duration.ofDays(30)

        private val TEMPLATES_EVERY: Duration = Duration.ofDays(1)

        /** After a refresh that failed. */
        private val TEMPLATES_RETRY: Duration = Duration.ofHours(1)

        /** SHA-256 of the normalized sender and the text; the text itself is not stored for it. */
        fun fingerprint(sms: IncomingSms): String {
            val d = MessageDigest.getInstance("SHA-256").digest((Normalizer.normalizeSender(sms.sender) + "\n" + sms.body).toByteArray())
            return d.joinToString("") { "%02x".format(it) }
        }
    }
}

/** The official templates' last refresh: [at] the last one that got an answer, [failed] whether the last try did not. */
data class TemplatesCheck(val at: Instant? = null, val running: Boolean = false, val failed: Boolean = false)

sealed interface TemplateSaved {
    data object Ok : TemplateSaved

    data class Invalid(val errors: List<TemplateSchema.Error>) : TemplateSaved

    data object NameTaken : TemplateSaved

    /** Its pattern can't be read in a short time ([PortableRegex.size]). */
    data object TooSlow : TemplateSaved

    data object NotStored : TemplateSaved
}

sealed interface TemplateDeleted {
    data object Ok : TemplateDeleted

    /** [profiles]: the names of those whose Card Bindings were set up with it. */
    data class InUse(val profiles: List<String>) : TemplateDeleted

    data object NotStored : TemplateDeleted
}
