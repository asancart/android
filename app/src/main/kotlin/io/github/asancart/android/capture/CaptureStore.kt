package io.github.asancart.android.capture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.asancart.android.core.capture.UnparsedReason
import io.github.asancart.android.core.capture.UnparsedSms
import io.github.asancart.android.core.deviceapi.ReportResult
import io.github.asancart.android.core.deviceapi.ShopRef
import io.github.asancart.android.core.heartbeat.HeartbeatStatus
import io.github.asancart.android.core.queue.Flush
import io.github.asancart.android.core.queue.QueueStatus
import io.github.asancart.android.core.queue.QueueStore
import io.github.asancart.android.core.queue.SendError
import io.github.asancart.android.core.queue.TransferReport
import io.github.asancart.android.core.template.StoredTemplate
import io.github.asancart.android.core.template.TemplateSchema
import io.github.asancart.android.core.time.Moment
import io.github.asancart.android.core.time.Wait
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Capture data on the phone, in app-private storage (backups are off): the unparsed list
 * (REQ-APP-015), the outgoing queue (REQ-APP-013) with the reports it sent and each Profile's send
 * and heartbeat state (T4.4), fingerprints of handled SMS, the Parser Templates and the inbox
 * checkpoint (REQ-APP-011). SMS text is kept only for unparsed SMS and for reported ones until
 * their answer, and never leaves the Device
 * (DEC-003).
 *
 * [name] null keeps the database in memory (tests).
 */
class CaptureStore(
    context: Context,
    name: String? = "capture.db",
    /** The id of the Shop a Profile is paired with now; null when it is paired with none, or isn't there. */
    private val shopOf: (profileId: String) -> String? = { null },
) : SQLiteOpenHelper(context, name, null, VERSION), QueueStore {
    /**
     * What was deleted is gone from the files too (T4.67): SQLite writes zeros over it, and the journal, which has the
     * pages as they were before, is emptied after each transaction. Newer Android versions do both by themselves; on
     * Android 7 an SMS stayed readable in the files until something else was written over it.
     */
    override fun onConfigure(db: SQLiteDatabase) {
        // Each answers with a row, so execSQL refuses them.
        for (pragma in listOf("secure_delete = ON", "journal_mode = TRUNCATE")) db.rawQuery("PRAGMA $pragma", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE unparsed (id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, sender TEXT NOT NULL, body TEXT NOT NULL, " +
                "received_at INTEGER NOT NULL, reason TEXT NOT NULL, template_name TEXT, templates_tried TEXT NOT NULL, report_id TEXT, " +
                "shop_id TEXT, shop_name TEXT)",
        )
        db.execSQL(
            "CREATE TABLE outgoing (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, card_keys TEXT NOT NULL, " +
                "amount INTEGER NOT NULL, sms_time INTEGER NOT NULL, reference TEXT, created_at INTEGER NOT NULL, bank_id TEXT, tries INTEGER NOT NULL DEFAULT 0, again_shop TEXT, " +
                "shop_id TEXT, shop_name TEXT)",
        )
        db.execSQL("CREATE TABLE seen (fingerprint TEXT NOT NULL, received_at INTEGER NOT NULL, inbox_id INTEGER, received INTEGER NOT NULL DEFAULT 1)")
        db.execSQL("CREATE INDEX seen_fingerprint ON seen (fingerprint)")
        db.execSQL("CREATE TABLE templates (id TEXT PRIMARY KEY, position INTEGER NOT NULL, bank_id TEXT, version INTEGER NOT NULL, custom INTEGER NOT NULL, body TEXT NOT NULL)")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        createSendTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 4) {
            if (!hasColumn(db, "unparsed", "report_id")) db.execSQL("ALTER TABLE unparsed ADD COLUMN report_id TEXT")
            if (!hasColumn(db, "outgoing", "bank_id")) db.execSQL("ALTER TABLE outgoing ADD COLUMN bank_id TEXT")
        }
        if (oldVersion < 5 && !hasColumn(db, "outgoing", "tries")) db.execSQL("ALTER TABLE outgoing ADD COLUMN tries INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 6 && !hasColumn(db, "seen", "received")) {
            db.execSQL("ALTER TABLE seen ADD COLUMN inbox_id INTEGER")
            db.execSQL("ALTER TABLE seen ADD COLUMN received INTEGER NOT NULL DEFAULT 1")
        }
        if (oldVersion < 2) {
            createSendTables(db)
        } else if (!hasColumn(db, "profile_state", "retry")) {
            // A version 2 from before the waits ran on the time since boot (T4.4 review): its send and
            // heartbeat state has other columns. Kept: counts, errors, the stopped state, the last SMS
            // and heartbeat; the waits, wall-clock times there, start over (due at once).
            db.execSQL("ALTER TABLE profile_state RENAME TO profile_state_v2")
            db.execSQL(PROFILE_STATE)
            db.execSQL(
                "INSERT INTO profile_state (profile_id, failures, last_error, stopped, last_sms_at, last_heartbeat_at, heartbeat_error) " +
                    "SELECT profile_id, failures, last_error, stopped, last_sms_at, last_heartbeat_at, heartbeat_error FROM profile_state_v2",
            )
            db.execSQL("DROP TABLE profile_state_v2")
        }
        if (oldVersion < 7) {
            for (column in listOf("card_keys", "reference", "bank_id", "shop_id")) if (!hasColumn(db, "sent", column)) db.execSQL("ALTER TABLE sent ADD COLUMN $column TEXT")
            if (!hasColumn(db, "outgoing", "again_shop")) db.execSQL("ALTER TABLE outgoing ADD COLUMN again_shop TEXT")
            if (!hasColumn(db, "profile_state", "cards_wait")) db.execSQL("ALTER TABLE profile_state ADD COLUMN cards_wait TEXT")
        }
        if (oldVersion < 8) {
            // What is there already gets its Shop from the Profile ([noteShop]), before anything is sent or paired.
            for (table in listOf("outgoing", "unparsed")) for (column in listOf("shop_id", "shop_name")) {
                if (!hasColumn(db, table, column)) db.execSQL("ALTER TABLE $table ADD COLUMN $column TEXT")
            }
        }
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("name")) else null }.any { it == column }
        }

    /**
     * T4.4 (version 2): the reports the queue sent, with their result (Activity, REQ-APP-030: REJECTED
     * ones show there), and per Profile its send retry state (REQ-APP-013, REQ-APP-014), last SMS and
     * last heartbeat (REQ-APP-029).
     */
    private fun createSendTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sent (client_report_id TEXT PRIMARY KEY, profile_id TEXT NOT NULL, amount INTEGER NOT NULL, " +
                "sms_time INTEGER NOT NULL, result TEXT NOT NULL, reason TEXT, sent_at INTEGER NOT NULL, " +
                "card_keys TEXT, reference TEXT, bank_id TEXT, shop_id TEXT)",
        )
        db.execSQL("CREATE INDEX sent_profile ON sent (profile_id, sent_at)")
        db.execSQL(PROFILE_STATE)
    }

    /** Runs [block] in one SQLite transaction: its writes commit together, or none of them do. */
    fun <T> inTransaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    // Unparsed list (REQ-APP-015)

    fun insertUnparsed(u: UnparsedSms) {
        writableDatabase.insertWithOnConflict("unparsed", null, u.values(), SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteUnparsed(id: String) {
        writableDatabase.delete("unparsed", "id = ?", arrayOf(id))
    }

    /**
     * Newest first; without the SMS of reports still to be answered, kept in case the target refuses them
     * ([UnparsedReason.REFUSED]). One that came for a Shop that the Profile isn't paired with any more is there, and says
     * so ([UnparsedReason.OTHER_SHOP]).
     */
    fun unparsed(): List<UnparsedSms> = readableDatabase.rawQuery(
        "SELECT u.*, o.client_report_id AS waiting FROM unparsed u LEFT JOIN outgoing o ON o.client_report_id = u.report_id AND o.again_shop IS NULL ORDER BY u.received_at DESC", null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val shop = c.getString(c.getColumnIndexOrThrow("shop_id"))?.let { ShopRef(it, c.getString(c.getColumnIndexOrThrow("shop_name")).orEmpty()) }
                val held = elsewhere(c.getString(c.getColumnIndexOrThrow("profile_id")), shop?.id)
                val waits = !c.isNull(c.getColumnIndexOrThrow("waiting"))
                val reason = UnparsedReason.valueOf(c.getString(c.getColumnIndexOrThrow("reason")))
                if (!held && reason == UnparsedReason.REFUSED && (waits || c.isNull(c.getColumnIndexOrThrow("report_id")))) continue
                add(
                    UnparsedSms(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        profileId = c.getString(c.getColumnIndexOrThrow("profile_id")),
                        sender = c.getString(c.getColumnIndexOrThrow("sender")),
                        body = c.getString(c.getColumnIndexOrThrow("body")),
                        receivedAt = Instant.ofEpochMilli(c.getLong(c.getColumnIndexOrThrow("received_at"))),
                        reason = if (held) UnparsedReason.OTHER_SHOP else reason,
                        templateName = c.getString(c.getColumnIndexOrThrow("template_name")),
                        templatesTried = c.getString(c.getColumnIndexOrThrow("templates_tried")).split('\n').filter { it.isNotEmpty() },
                        reportId = c.getString(c.getColumnIndexOrThrow("report_id")),
                        shop = shop,
                        waits = waits,
                    ),
                )
            }
        }
    }

    private fun UnparsedSms.values() = ContentValues().apply {
        put("id", id)
        put("profile_id", profileId)
        put("sender", sender)
        put("body", body)
        put("received_at", receivedAt.toEpochMilli())
        put("reason", reason.name)
        put("template_name", templateName)
        put("templates_tried", templatesTried.joinToString("\n"))
        put("report_id", reportId)
        put("shop_id", shop?.id)
        put("shop_name", shop?.name)
    }

    // Outgoing queue, one per Profile (REQ-APP-013)

    /** [shopId] waits for a Shop that [profileId] isn't paired with now. */
    private fun elsewhere(profileId: String, shopId: String?): Boolean = shopId != null && shopOf(profileId).let { it != null && it != shopId }

    /** [shop]: whom the report is for, as its Card Keys are that Shop's; nobody else ever gets it. */
    fun enqueue(profileId: String, report: TransferReport, now: Instant, shop: ShopRef? = null) {
        val v = ContentValues().apply {
            put("client_report_id", report.clientReportId)
            put("profile_id", profileId)
            put("card_keys", report.cardKeys.joinToString("\n"))
            put("amount", report.amount)
            put("sms_time", report.smsTime.toEpochMilli())
            put("reference", report.reference)
            put("bank_id", report.bankId)
            put("created_at", now.toEpochMilli())
            put("shop_id", shop?.id)
            put("shop_name", shop?.name)
        }
        writableDatabase.insertWithOnConflict("outgoing", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /**
     * Notes [shop] as the one that the queue and the unparsed list of [profileId] are for, where none is noted: from before version 8.
     * Called with the Shop the Profile has, at the start, before each send and before it is paired again, so nothing
     * is without one when the Shop changes.
     */
    fun noteShop(profileId: String, shop: ShopRef) {
        inTransaction {
            writableDatabase.execSQL("UPDATE outgoing SET shop_id = ?, shop_name = ? WHERE profile_id = ? AND shop_id IS NULL AND again_shop IS NULL", arrayOf(shop.id, shop.name, profileId))
            writableDatabase.execSQL("UPDATE unparsed SET shop_id = ?, shop_name = ? WHERE profile_id = ? AND shop_id IS NULL", arrayOf(shop.id, shop.name, profileId))
        }
    }

    /** What is sent again is dropped for any Shop but [shopId]: the first one has it, or asks again. */
    fun dropAgain(profileId: String, shopId: String) {
        writableDatabase.delete("outgoing", "profile_id = ? AND again_shop <> ?", arrayOf(profileId, shopId))
    }

    /** How many new reports wait, by Profile id and the name of the Shop they are for. */
    fun waitingByShop(): Map<String, List<Pair<String, Int>>> =
        readableDatabase.rawQuery("SELECT profile_id, shop_name, COUNT(*) FROM outgoing WHERE again_shop IS NULL AND shop_name IS NOT NULL GROUP BY profile_id, shop_id, shop_name ORDER BY MIN(created_at)", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to (c.getString(1) to c.getInt(2))) }.groupBy({ it.first }, { it.second })
        }

    /** Takes a report not sent yet out of the queue: a new one replaces it (REQ-APP-015 re-read). */
    fun withdraw(clientReportId: String) {
        writableDatabase.delete("outgoing", "client_report_id = ?", arrayOf(clientReportId))
    }

    /** Reports taken back while they may have been on their way: their answer still counts as sent ([settle]). */
    private val recalled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Takes a report back for good, as the user says that it is no deposit. True: it may have reached the
     * target before, so it isn't held back for sure.
     */
    fun recall(clientReportId: String): Boolean = inTransaction {
        val tries = readableDatabase.rawQuery("SELECT tries FROM outgoing WHERE client_report_id = ?", arrayOf(clientReportId)).use { c -> if (c.moveToFirst()) c.getInt(0) else null }
        withdraw(clientReportId)
        when (tries) {
            null -> readableDatabase.rawQuery("SELECT 1 FROM sent WHERE client_report_id = ? AND result <> ?", arrayOf(clientReportId, ReportResult.Outcome.REJECTED.name)).use { it.moveToFirst() }
            0 -> false
            else -> true.also { recalled += clientReportId }
        }
    }

    override fun trying(batch: List<TransferReport>, shopId: String?): List<TransferReport> {
        fun isFor(r: TransferReport) =
            readableDatabase.rawQuery("SELECT 1 FROM outgoing WHERE client_report_id = ? AND (COALESCE(again_shop, shop_id) IS NULL OR COALESCE(again_shop, shop_id) = ?)", arrayOf(r.clientReportId, shopId.orEmpty())).use { it.moveToFirst() }
        return try {
            inTransaction {
                batch.filter(::isFor).filter { addTries(it, 1) }
            }
        } catch (e: RuntimeException) {
            // A full disk takes no mark. A deposit doesn't wait for that, and another Shop's report still doesn't go.
            batch.filter(::isFor)
        }
    }

    override fun notTaken(batch: List<TransferReport>) = inTransaction { batch.forEach { addTries(it, -1) } }

    /** False: it isn't in the queue any more. */
    private fun addTries(report: TransferReport, n: Int): Boolean =
        writableDatabase.compileStatement("UPDATE outgoing SET tries = tries + $n WHERE client_report_id = ?").use {
            it.bindString(1, report.clientReportId)
            it.executeUpdateDelete() > 0
        }

    /** Oldest first. */
    fun pending(profileId: String): List<TransferReport> = pending(profileId, Int.MAX_VALUE)

    /**
     * The oldest [limit], oldest first (ties: insertion order); those that are sent again after all the others. Without
     * those that wait for another Shop than the Profile's.
     */
    override fun pending(profileId: String, limit: Int): List<TransferReport> =
        readableDatabase.query("outgoing", null, "profile_id = ? AND $FOR_SHOP", arrayOf(profileId, shopOf(profileId).orEmpty()), null, null, "again_shop IS NOT NULL, created_at ASC, rowid ASC", limit.toString()).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TransferReport(
                            clientReportId = c.getString(c.getColumnIndexOrThrow("client_report_id")),
                            cardKeys = c.getString(c.getColumnIndexOrThrow("card_keys")).split('\n'),
                            amount = c.getLong(c.getColumnIndexOrThrow("amount")),
                            smsTime = Instant.ofEpochMilli(c.getLong(c.getColumnIndexOrThrow("sms_time"))),
                            reference = c.getString(c.getColumnIndexOrThrow("reference")),
                            bankId = c.getString(c.getColumnIndexOrThrow("bank_id")),
                        ),
                    )
                }
            }
        }

    override fun pendingCount(profileId: String): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM outgoing WHERE profile_id = ? AND $FOR_SHOP", arrayOf(profileId, shopOf(profileId).orEmpty())).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** REQ-DEV-011: each item with a result leaves the queue and is kept as sent, in one transaction. */
    override fun settle(profileId: String, results: List<Pair<TransferReport, ReportResult>>, at: Instant, shopId: String?) {
        inTransaction {
            for ((report, result) in results) {
                val again = readableDatabase.rawQuery("SELECT 1 FROM outgoing WHERE client_report_id = ? AND again_shop IS NOT NULL", arrayOf(report.clientReportId)).use { it.moveToFirst() }
                val gone = writableDatabase.delete("outgoing", "client_report_id = ? AND profile_id = ?", arrayOf(report.clientReportId, profileId))
                if (gone == 0 && !recalled.remove(report.clientReportId)) continue
                // REQ-APP-007: the answer settles what the SMS was kept for, or it stays for the user.
                if (result.result != ReportResult.Outcome.REJECTED) {
                    writableDatabase.delete("unparsed", "report_id = ?", arrayOf(report.clientReportId))
                }
                val refused = result.result == ReportResult.Outcome.REJECTED
                if (again) {
                    // Activity keeps the first answer and its time, unless the target lost the report and won't have it now.
                    if (refused) writableDatabase.update("sent", ContentValues().apply {
                        put("result", result.result.name)
                        put("reason", result.reason)
                        KEPT.forEach(::putNull)
                    }, "client_report_id = ?", arrayOf(report.clientReportId))
                    continue
                }
                writableDatabase.insertWithOnConflict("sent", null, ContentValues().apply {
                    put("client_report_id", report.clientReportId)
                    put("profile_id", profileId)
                    put("amount", report.amount)
                    put("sms_time", report.smsTime.toEpochMilli())
                    put("result", result.result.name)
                    put("reason", result.reason)
                    put("sent_at", at.toEpochMilli())
                    if (!refused && shopId != null) {
                        put("card_keys", report.cardKeys.joinToString("\n"))
                        put("reference", report.reference)
                        put("bank_id", report.bankId)
                        put("shop_id", shopId)
                    }
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            pruneSent(profileId, at)
        }
    }

    /**
     * What is needed to send an answered report again stays for [AGAIN_KEEP], of the newest [AGAIN_MAX] of a
     * Profile. Activity keeps the newest [SENT_KEEP] without it.
     */
    fun pruneSent(profileId: String, now: Instant) {
        val newest = "client_report_id NOT IN (SELECT client_report_id FROM sent WHERE profile_id = ? ORDER BY sent_at DESC LIMIT"
        inTransaction {
            writableDatabase.execSQL(
                "UPDATE sent SET ${KEPT.joinToString { "$it = NULL" }} WHERE profile_id = ? AND card_keys IS NOT NULL AND (sent_at < ${now.minus(AGAIN_KEEP).toEpochMilli()} OR $newest $AGAIN_MAX))",
                arrayOf(profileId, profileId),
            )
            writableDatabase.execSQL("DELETE FROM sent WHERE profile_id = ? AND card_keys IS NULL AND $newest $SENT_KEEP)", arrayOf(profileId, profileId))
        }
    }

    /**
     * Queues the reports again that [shopId] answered ACCEPTED or DUPLICATE since [from], as they were and under their
     * old ids, so the target knows those it still has (REQ-DEV-014). [asked]: the time the target asked with, null from
     * the user. Each time counts once, earlier or later than the ones before, as the first may have been a mistake; a
     * target that goes back and forth between two gets one resend for each. Not within [AGAIN_PAUSE] of the last, and
     * [AGAIN_TIMES] at most in [AGAIN_KEEP], for a target whose time changes with every answer. All in one transaction:
     * a process that ends here has queued them and remembers it, or neither. Null: nothing to do.
     */
    fun sendAgain(profileId: String, shopId: String, from: Instant, asked: Instant?, now: Instant): Int? = inTransaction {
        val key = KEY_SENT_AGAIN + profileId
        if (asked != null) {
            // One per line, the newest last: the time asked with, and when it was done.
            val done = meta(key).orEmpty().lines().mapNotNull { line ->
                runCatching { line.split('|').let { (time, at) -> Instant.parse(time) to Instant.ofEpochMilli(at.toLong()) } }.getOrNull()
            }
            if (done.any { it.first == asked }) return@inTransaction null
            // One done in the future: the phone's clock was set back since.
            fun within(span: Duration) = done.count { (_, at) -> at <= now && Duration.between(at, now) < span }
            if (within(AGAIN_PAUSE) > 0 || within(AGAIN_KEEP) >= AGAIN_TIMES) return@inTransaction null
            setMeta(key, (done + (asked to now)).takeLast(AGAIN_REMEMBERED).joinToString("\n") { (time, at) -> "$time|${at.toEpochMilli()}" })
        }
        writableDatabase.compileStatement(
            "INSERT OR IGNORE INTO outgoing (client_report_id, profile_id, card_keys, amount, sms_time, reference, bank_id, created_at, again_shop) " +
                "SELECT client_report_id, profile_id, card_keys, amount, sms_time, reference, bank_id, sent_at, shop_id FROM sent " +
                "WHERE profile_id = ? AND shop_id = ? AND card_keys IS NOT NULL AND sent_at >= ${from.toEpochMilli()}",
        ).use {
            it.bindString(1, profileId)
            it.bindString(2, shopId)
            it.executeUpdateDelete()
        }
    }

    /** The Profiles with a report that is being sent again. */
    fun sendingAgain(): Set<String> =
        readableDatabase.rawQuery("SELECT DISTINCT profile_id FROM outgoing WHERE again_shop IS NOT NULL", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    /** Profile id and Shop id of the reports that can be sent again. */
    fun canSendAgain(): Set<Pair<String, String>> =
        readableDatabase.rawQuery("SELECT DISTINCT profile_id, shop_id FROM sent WHERE card_keys IS NOT NULL", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }

    /** The Profiles whose last answer refused a report that is still in the unparsed list: one taken off it is dealt with (T4.58). */
    fun lastRefused(): Set<String> =
        readableDatabase.rawQuery("SELECT DISTINCT profile_id FROM sent s WHERE result = ? AND sent_at = (SELECT MAX(sent_at) FROM sent WHERE profile_id = s.profile_id) AND EXISTS (SELECT 1 FROM unparsed WHERE report_id = s.client_report_id)", arrayOf(ReportResult.Outcome.REJECTED.name)).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    /** Sent reports of every Profile, newest first (Activity). */
    fun sent(limit: Int = SENT_KEEP): List<SentReport> =
        readableDatabase.query("sent", null, null, null, null, null, "sent_at DESC, sms_time DESC", limit.toString()).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        SentReport(
                            clientReportId = c.getString(c.getColumnIndexOrThrow("client_report_id")),
                            profileId = c.getString(c.getColumnIndexOrThrow("profile_id")),
                            amount = c.getLong(c.getColumnIndexOrThrow("amount")),
                            smsTime = Instant.ofEpochMilli(c.getLong(c.getColumnIndexOrThrow("sms_time"))),
                            result = ReportResult.Outcome.valueOf(c.getString(c.getColumnIndexOrThrow("result"))),
                            reason = c.getString(c.getColumnIndexOrThrow("reason")),
                            sentAt = Instant.ofEpochMilli(c.getLong(c.getColumnIndexOrThrow("sent_at"))),
                        ),
                    )
                }
            }
        }

    /** Every queued report that can go, with its Profile, oldest first (Activity's queue tab). */
    fun queued(): List<Pair<String, TransferReport>> =
        readableDatabase.query("outgoing", null, null, null, null, null, "again_shop IS NOT NULL, created_at ASC, rowid ASC").use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (elsewhere(c.getString(c.getColumnIndexOrThrow("profile_id")), c.getString(c.getColumnIndexOrThrow(if (c.isNull(c.getColumnIndexOrThrow("again_shop"))) "shop_id" else "again_shop")))) continue
                    add(
                        c.getString(c.getColumnIndexOrThrow("profile_id")) to TransferReport(
                            clientReportId = c.getString(c.getColumnIndexOrThrow("client_report_id")),
                            cardKeys = c.getString(c.getColumnIndexOrThrow("card_keys")).split('\n'),
                            amount = c.getLong(c.getColumnIndexOrThrow("amount")),
                            smsTime = Instant.ofEpochMilli(c.getLong(c.getColumnIndexOrThrow("sms_time"))),
                            reference = c.getString(c.getColumnIndexOrThrow("reference")),
                            bankId = c.getString(c.getColumnIndexOrThrow("bank_id")),
                        ),
                    )
                }
            }
        }

    // Per-Profile send and heartbeat state (T4.4)

    fun profileStates(): Map<String, ProfileSendState> =
        readableDatabase.query("profile_state", null, null, null, null, null, null).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    fun long(col: String) = c.getColumnIndexOrThrow(col).let { if (c.isNull(it)) null else Instant.ofEpochMilli(c.getLong(it)) }
                    fun str(col: String) = c.getString(c.getColumnIndexOrThrow(col))
                    val id = str("profile_id")
                    put(
                        id,
                        ProfileSendState(
                            queue = QueueStatus(
                                failures = c.getInt(c.getColumnIndexOrThrow("failures")),
                                retry = Waits.decode(str("retry")),
                                lastError = SendErrors.decode(str("last_error")),
                                stopped = str("stopped")?.let { runCatching { Flush.Stop.valueOf(it) }.getOrNull() },
                            ),
                            lastSmsAt = long("last_sms_at"),
                            heartbeat = HeartbeatStatus(
                                lastSentAt = long("last_heartbeat_at"),
                                since = Waits.decodeMoment(str("heartbeat_since")),
                                failures = c.getInt(c.getColumnIndexOrThrow("heartbeat_failures")),
                                retry = Waits.decode(str("heartbeat_retry")),
                                error = SendErrors.decode(str("heartbeat_error")),
                            ),
                            cards = Waits.decode(str("cards_wait")),
                        ),
                    )
                }
            }
        }

    /** [state]'s queue and heartbeat; the last SMS has its own write ([setLastSmsAt]). */
    fun setSendState(profileId: String, state: ProfileSendState) = upsertState(profileId, ContentValues().apply {
        put("failures", state.queue.failures)
        put("retry", Waits.encode(state.queue.retry))
        put("last_error", SendErrors.encode(state.queue.lastError))
        put("stopped", state.queue.stopped?.name)
        put("last_heartbeat_at", state.heartbeat.lastSentAt?.toEpochMilli())
        put("heartbeat_since", Waits.encode(state.heartbeat.since))
        put("heartbeat_failures", state.heartbeat.failures)
        put("heartbeat_retry", Waits.encode(state.heartbeat.retry))
        put("heartbeat_error", SendErrors.encode(state.heartbeat.error))
        put("cards_wait", Waits.encode(state.cards))
    })

    /** Keeps the latest: an inbox re-scan can handle an older SMS after a newer one. */
    fun setLastSmsAt(profileId: String, at: Instant) {
        inTransaction {
            writableDatabase.insertWithOnConflict("profile_state", null, ContentValues().apply { put("profile_id", profileId) }, SQLiteDatabase.CONFLICT_IGNORE)
            writableDatabase.execSQL(
                "UPDATE profile_state SET last_sms_at = ? WHERE profile_id = ? AND (last_sms_at IS NULL OR last_sms_at < ?)",
                arrayOf<Any>(at.toEpochMilli(), profileId, at.toEpochMilli()),
            )
        }
    }

    private fun upsertState(profileId: String, v: ContentValues) {
        inTransaction {
            writableDatabase.insertWithOnConflict("profile_state", null, ContentValues().apply { put("profile_id", profileId) }, SQLiteDatabase.CONFLICT_IGNORE)
            writableDatabase.update("profile_state", v, "profile_id = ?", arrayOf(profileId))
        }
    }

    fun pendingCounts(): Map<String, Int> =
        readableDatabase.rawQuery("SELECT profile_id, COALESCE(again_shop, shop_id), COUNT(*) FROM outgoing GROUP BY 1, 2", null).use { c ->
            buildMap { while (c.moveToNext()) if (!elsewhere(c.getString(0), c.getString(1))) merge(c.getString(0), c.getInt(2), Int::plus) }
        }

    /** Every Profile that has something here ([deleteProfileData]). */
    fun profileIds(): Set<String> =
        readableDatabase.rawQuery(
            "SELECT profile_id FROM outgoing UNION SELECT profile_id FROM unparsed UNION SELECT profile_id FROM sent UNION SELECT profile_id FROM profile_state " +
                PROFILE_KEYS.joinToString(" ") { "UNION SELECT substr(key, ${it.length + 1}) FROM meta WHERE substr(key, 1, ${it.length}) = '$it'" },
            null,
        ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    /** Every Profile with a report that wasn't sent or an SMS that wasn't read: what may still become a report. */
    fun waitingProfileIds(): Set<String> =
        readableDatabase.rawQuery("SELECT profile_id FROM outgoing UNION SELECT profile_id FROM unparsed", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    /**
     * A removed Profile's queue and unparsed SMS (REQ-APP-030, REQ-APP-040: the queue goes after the
     * warning). Both in one transaction.
     */
    fun deleteProfileData(profileId: String) {
        inTransaction {
            writableDatabase.delete("outgoing", "profile_id = ?", arrayOf(profileId))
            writableDatabase.delete("unparsed", "profile_id = ?", arrayOf(profileId))
            writableDatabase.delete("sent", "profile_id = ?", arrayOf(profileId))
            writableDatabase.delete("profile_state", "profile_id = ?", arrayOf(profileId))
            for (key in PROFILE_KEYS) writableDatabase.delete("meta", "key = ?", arrayOf(key + profileId))
        }
    }

    // Handled SMS, so the receiver and the inbox re-scan never handle one SMS twice

    /**
     * Whether an SMS was handled already. [inboxId]: its row, when the re-scan found it; null from the receiver.
     * One SMS comes once each way at most, so the same text twice the same way is two SMS (T4.58). What came the
     * other way is paired with this one here.
     */
    fun arrival(fingerprint: String, at: Instant, windowMillis: Long, inboxId: Long?): Arrival = inTransaction {
        val near = "fingerprint = ? AND received_at BETWEEN ${at.toEpochMilli() - windowMillis} AND ${at.toEpochMilli() + windowMillis}"
        fun first(more: String): Long? =
            readableDatabase.rawQuery("SELECT rowid FROM seen WHERE $near$more ORDER BY ABS(received_at - ${at.toEpochMilli()}) LIMIT 1", arrayOf(fingerprint))
                .use { if (it.moveToFirst()) it.getLong(0) else null }
        if (first("") == null) return@inTransaction Arrival.NEW
        if (inboxId != null && first(" AND inbox_id = $inboxId") != null) return@inTransaction Arrival.KNOWN
        val pair = first(if (inboxId == null) " AND received = 0" else " AND inbox_id IS NULL") ?: return@inTransaction Arrival.REPEATED
        writableDatabase.execSQL("UPDATE seen SET ${if (inboxId == null) "received = 1" else "inbox_id = $inboxId"} WHERE rowid = $pair")
        Arrival.KNOWN
    }

    /** Throws on failure, so a caller's [inTransaction] rolls back the writes made with it. */
    fun markSeen(fingerprint: String, at: Instant, inboxId: Long?) {
        writableDatabase.insertOrThrow("seen", null, ContentValues().apply {
            put("fingerprint", fingerprint)
            put("received_at", at.toEpochMilli())
            put("inbox_id", inboxId)
            put("received", if (inboxId == null) 1 else 0)
        })
    }

    /**
     * Keeps the newest [keep] fingerprints. By count and not by age: a clock that was ahead for a moment
     * would throw them all out, and the same SMS could be reported again (T4.40).
     */
    fun pruneSeen(keep: Int = SEEN_KEEP) {
        writableDatabase.execSQL("DELETE FROM seen WHERE rowid <= (SELECT MAX(rowid) FROM seen) - $keep")
    }

    // Parser Templates, in stored order (REQ-DEV-053 ties)

    fun templates(): List<StoredTemplate> = readableDatabase.query("templates", null, null, null, null, null, "position ASC").use { c ->
        buildList {
            while (c.moveToNext()) {
                val parsed = TemplateSchema.parse(c.getString(c.getColumnIndexOrThrow("body")))
                if (parsed is TemplateSchema.Result.Valid) {
                    add(
                        StoredTemplate(
                            id = c.getString(c.getColumnIndexOrThrow("id")),
                            bankId = c.getString(c.getColumnIndexOrThrow("bank_id")),
                            version = c.getInt(c.getColumnIndexOrThrow("version")),
                            custom = c.getInt(c.getColumnIndexOrThrow("custom")) == 1,
                            template = parsed.template,
                        ),
                    )
                }
            }
        }
    }

    fun replaceTemplates(list: List<StoredTemplate>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("templates", null, null)
            list.forEachIndexed { i, t ->
                db.insertOrThrow("templates", null, ContentValues().apply {
                    put("id", t.id)
                    put("position", i)
                    put("bank_id", t.bankId)
                    put("version", t.version)
                    put("custom", if (t.custom) 1 else 0)
                    put("body", TemplateSchema.toJson(t.template))
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // Small settings

    fun meta(key: String): String? =
        readableDatabase.query("meta", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    fun setMeta(key: String, value: String) {
        writableDatabase.insertWithOnConflict("meta", null, ContentValues().apply {
            put("key", key)
            put("value", value)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    companion object {
        /**
         * 2: T4.4's sent and profile_state tables. 3: profile_state with waits on the time since boot
         * (a version 2 can have either profile_state, see [onUpgrade]). 4: the bank of a queued report,
         * and the report an unparsed SMS went out with (T4.44). 5: how often a queued report may have
         * reached the target. 6: which way a handled SMS came (T4.58). 7: what it takes to send an answered
         * report again, and when Cards are asked for (T4.73). 8: the Shop a queued report and an unparsed SMS are for (T4.80).
         */
        private const val VERSION = 8

        /** Of a sent report: what only sending it again needs. */
        private val KEPT = listOf("card_keys", "reference", "bank_id", "shop_id")

        /** Takes the id of the Shop the Profile is paired with; all when that is empty. */
        private const val FOR_SHOP = "(?2 = '' OR COALESCE(again_shop, shop_id, ?2) = ?2)"

        private const val PROFILE_STATE =
            "CREATE TABLE profile_state (profile_id TEXT PRIMARY KEY, failures INTEGER NOT NULL DEFAULT 0, retry TEXT, " +
                "last_error TEXT, stopped TEXT, last_sms_at INTEGER, last_heartbeat_at INTEGER, heartbeat_since TEXT, " +
                "heartbeat_failures INTEGER NOT NULL DEFAULT 0, heartbeat_retry TEXT, heartbeat_error TEXT, cards_wait TEXT)"

        /** Sent reports kept per Profile for Activity. */
        const val SENT_KEEP = 200

        /** How long an answered report can be sent again: a restore of the target's database may take a weekend. */
        val AGAIN_KEEP: Duration = Duration.ofHours(72)

        /** Of one Profile, so that a clock that was ahead doesn't keep them for ever. */
        const val AGAIN_MAX = 5_000

        /** Between two resends that a target asks for. */
        val AGAIN_PAUSE: Duration = Duration.ofHours(1)

        /** Resends a target gets within [AGAIN_KEEP]: a wrong time, its correction and another restore are fewer. */
        const val AGAIN_TIMES = 5

        /** The times that are known as done, also long after: a target may go on sending one for weeks. */
        const val AGAIN_REMEMBERED = 20

        /** Fingerprints of handled SMS kept, a few megabytes: years of SMS on most phones. */
        const val SEEN_KEEP = 20_000
        const val KEY_INBOX_CHECKPOINT = "inbox_checkpoint"
        const val KEY_INBOX_LAST_ID = "inbox_last_id"

        /** Followed by the Profile's id: the revoked time the user was notified of (T4.49). */
        const val KEY_REVOKED_TOLD = "revoked_told:"

        /** Followed by the Profile's id: the times the target asked for reports again with, and when that was done (T4.73). */
        const val KEY_SENT_AGAIN = "sent_again:"
        private val PROFILE_KEYS = listOf(KEY_REVOKED_TOLD, KEY_SENT_AGAIN)
        const val KEY_TEMPLATES_SINCE = "templates_since"

        /** The phone's time of the last answer; [KEY_TEMPLATES_SINCE] is the target's. */
        const val KEY_TEMPLATES_CHECKED = "templates_checked"
    }
}

/** What [CaptureStore.arrival] says of an SMS: not seen yet, handled already, or another one with the same text. */
enum class Arrival { NEW, KNOWN, REPEATED }

/** A Transfer Report the target answered (Activity): no Card Keys, reference or SMS data. */
data class SentReport(
    val clientReportId: String,
    val profileId: String,
    val amount: Long,
    val smsTime: Instant,
    val result: ReportResult.Outcome,
    val reason: String?,
    val sentAt: Instant,
)

/** A Profile's send and heartbeat state on the phone (REQ-APP-014, REQ-APP-029). */
data class ProfileSendState(
    val queue: QueueStatus = QueueStatus(),
    val lastSmsAt: Instant? = null,
    val heartbeat: HeartbeatStatus = HeartbeatStatus(),
    /** Until the Cards are asked for again, from the last answer; null: none was noted yet. */
    val cards: Wait? = null,
)

/** [Wait] as one text column: length, then its [Moment] (wall clock, time since boot, boot count); milliseconds. */
internal object Waits {
    fun encode(w: Wait?): String? = w?.let { "${it.length.toMillis()}|${encode(it.from)}" }

    fun encode(m: Moment?): String? = m?.let { "${it.wall.toEpochMilli()}|${it.elapsedMs}|${it.boot}" }

    /** Null, so nothing to wait for, when [s] isn't one. */
    fun decode(s: String?): Wait? {
        val length = s?.substringBefore('|')?.toLongOrNull() ?: return null
        return decodeMoment(s.substringAfter('|'))?.let { Wait(it, Duration.ofMillis(length)) }
    }

    fun decodeMoment(s: String?): Moment? {
        val f = s?.split('|')?.map { it.toLongOrNull() ?: return null } ?: return null
        return if (f.size == 3) Moment(Instant.ofEpochMilli(f[0]), f[1], f[2].toInt()) else null
    }
}

/** [SendError] as one text column: `A` status, code, Retry-After and message; `U` and the reason. */
internal object SendErrors {
    fun encode(e: SendError?): String? = when (e) {
        null -> null
        is SendError.Answer -> listOf("A", e.httpStatus.toString(), e.code, e.retryAfterSec?.toString().orEmpty(), e.message).joinToString("\u001F")
        is SendError.Unreachable -> "U\u001F" + e.reason
    }

    fun decode(s: String?): SendError? {
        if (s == null) return null
        val f = s.split('\u001F', limit = 5)
        return when {
            f[0] == "U" && f.size == 2 -> SendError.Unreachable(f[1])
            f[0] == "A" && f.size == 5 -> SendError.Answer(f[1].toIntOrNull() ?: 0, f[2], f[4], f[3].toLongOrNull())
            else -> null
        }
    }
}
