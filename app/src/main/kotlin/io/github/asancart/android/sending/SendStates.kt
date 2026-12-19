package io.github.asancart.android.sending

import io.github.asancart.android.capture.CaptureStore
import io.github.asancart.android.capture.ProfileSendState
import io.github.asancart.android.log.AppLog

/**
 * Each Profile's send and heartbeat state, on disk ([CaptureStore]). While the disk takes no writes
 * (it is full) the newest state is kept in memory, so retries still back off instead of going on at
 * once; the next change that can be written brings the disk up to date.
 */
class SendStates(private val store: CaptureStore, private val log: AppLog) {
    private val unwritten = HashMap<String, ProfileSendState>()

    @Synchronized
    fun all(): Map<String, ProfileSendState> {
        val onDisk = store.profileStates()
        // The last SMS is written by the capture.
        return onDisk + unwritten.mapValues { (id, s) -> s.copy(lastSmsAt = onDisk[id]?.lastSmsAt) }
    }

    @Synchronized
    fun get(profileId: String): ProfileSendState = all()[profileId] ?: ProfileSendState()

    @Synchronized
    fun update(profileId: String, change: (ProfileSendState) -> ProfileSendState) {
        val old = get(profileId)
        val new = change(old)
        if (new == old && profileId !in unwritten) return
        unwritten[profileId] = new
        try {
            store.setSendState(profileId, new)
            unwritten -= profileId
        } catch (e: RuntimeException) {
            log.error("send_state_not_written", e)
        }
    }

    /** Removed Profiles keep nothing here. */
    @Synchronized
    fun keepOnly(profileIds: Set<String>) {
        unwritten.keys.retainAll(profileIds)
    }
}
