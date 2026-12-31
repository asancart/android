package io.github.asancart.android.capture

import android.content.Context
import android.provider.Telephony

/**
 * One row of the system SMS inbox. [dateMillis] is the receive time the SMS app stored, by the phone's clock;
 * [sentMillis] the time the network gave the SMS, 0 when it isn't known.
 */
data class InboxSms(val id: Long, val address: String, val body: String, val dateMillis: Long, val sentMillis: Long = 0) {
    override fun toString(): String = "InboxSms(id=$id, address=$address, body=<${body.length} chars>, dateMillis=$dateMillis)"
}

/**
 * How far the inbox was read. The date alone isn't enough: it is the phone's clock at the time, and an
 * SMS that came after the clock was set back has an earlier one than an SMS handled before it (T4.40).
 */
data class InboxMark(val dateMillis: Long, val lastId: Long?)

/** The inbox, for the re-scan on every start (REQ-APP-011) and Card Binding setup (REQ-APP-025). */
interface InboxSource {
    /** Rows with a later date, or a higher id, than [mark]'s, by date; empty without the read SMS permission. */
    fun readSince(mark: InboxMark): List<InboxSms>

    /** The highest row id now, 0 for an empty inbox; null when the inbox can't be read. */
    fun lastId(): Long?
}

class AndroidInbox(private val context: Context, private val permissions: SmsPermissions) : InboxSource {
    override fun readSince(mark: InboxMark): List<InboxSms> {
        if (!permissions.canReadInbox()) return emptyList()
        val byId = mark.lastId?.let { " OR ${Telephony.Sms._ID} > $it" }.orEmpty()
        val projection = arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT)
        val cursor = context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            projection,
            "${Telephony.Sms.DATE} > ?$byId",
            arrayOf(mark.dateMillis.toString()),
            "${Telephony.Sms.DATE} ASC",
        ) ?: return emptyList()
        return cursor.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(InboxSms(id = c.getLong(0), address = c.getString(1).orEmpty(), body = c.getString(2).orEmpty(), dateMillis = c.getLong(3), sentMillis = c.getLong(4)))
                }
            }
        }
    }

    override fun lastId(): Long? {
        if (!permissions.canReadInbox()) return null
        val cursor = context.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, "${Telephony.Sms._ID} DESC") ?: return null
        return cursor.use { c -> if (c.moveToFirst()) c.getLong(0) else 0 }
    }
}
