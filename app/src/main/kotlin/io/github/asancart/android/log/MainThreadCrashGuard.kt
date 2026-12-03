package io.github.asancart.android.log

import android.os.Handler
import android.os.Looper
import android.os.Process
import kotlin.system.exitProcess

/**
 * Catches what the main thread throws before Android treats it as uncaught (T4.3 QA, qa-40 (c)). From
 * Android 8 (API 26) the runtime logs every uncaught exception to logcat, its whole trace included,
 * before any handler the app sets. An exception caught here never gets that far: it goes to the app's
 * crash handler (the masked local log, then ACRA, REQ-OPS-013), which ends the process. So in release
 * builds a main-thread crash writes no trace to logcat (REQ-OPS-003).
 *
 * The guard runs the main looper inside one of its own messages, so a throw from any later message
 * unwinds to it instead of to `ActivityThread.main`. Android 11 and later note that nested loop once
 * in logcat ("Loop again would have the queued messages ..."), without a trace. Exceptions thrown on
 * other threads, or before [install] runs, still reach Android's own logging.
 */
object MainThreadCrashGuard {
    /**
     * Posts the guard at the front of the main queue. [handler] gets the main thread and what it threw;
     * then [end] ends the process, as a crash would, unless the handler already did.
     */
    fun install(handler: Thread.UncaughtExceptionHandler, end: () -> Unit = ::endProcess) {
        val main = Looper.getMainLooper()
        Handler(main).postAtFrontOfQueue {
            try {
                Looper.loop()
            } catch (e: Throwable) {
                try {
                    handler.uncaughtException(main.thread, e)
                } finally {
                    end()
                }
            }
        }
    }

    private fun endProcess() {
        Process.killProcess(Process.myPid())
        exitProcess(10)
    }
}
