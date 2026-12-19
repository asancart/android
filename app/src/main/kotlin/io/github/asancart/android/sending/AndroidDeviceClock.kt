package io.github.asancart.android.sending

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import io.github.asancart.android.core.time.DeviceClock
import io.github.asancart.android.core.time.Moment
import java.time.Instant

/** The phone's clocks: wall time, time since boot (sleep included) and the boot count. */
class AndroidDeviceClock(context: Context) : DeviceClock {
    /** It can't change while this process runs. */
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    override fun now() = Moment(Instant.now(), SystemClock.elapsedRealtime(), boot)
}
