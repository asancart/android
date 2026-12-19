package io.github.asancart.android.sending

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.asancart.android.AsancartApp

/**
 * After a reboot the system keeps the send job by the wall clock: if the phone's clock was set back
 * meanwhile, the job would go off only when the clock gets there again (seen on API 24). So the app
 * sets a wake-up of its own once the phone has started; the run works out the rest (T4.4).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        (context.applicationContext as AsancartApp).container.sending.guard()
    }
}
