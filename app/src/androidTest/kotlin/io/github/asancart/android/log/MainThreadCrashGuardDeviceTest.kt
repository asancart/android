package io.github.asancart.android.log

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * qa-40 (c): a main-thread throw reaches the app's crash handler before Android's runtime logs it as
 * uncaught (API 26 and later), so a release build writes no trace to logcat. The app has its own guard
 * installed already; this test nests a second one whose `end` keeps the process alive.
 */
@RunWith(AndroidJUnit4::class)
class MainThreadCrashGuardDeviceTest {
    private val main = Handler(Looper.getMainLooper())

    @Test
    fun aMainThreadThrowGoesToTheHandlerBeforeAndroidLogsIt() {
        val caught = AtomicReference<Pair<Thread, Throwable>>()
        val handled = CountDownLatch(1)
        val ended = AtomicInteger()
        val endedOnce = CountDownLatch(1)
        val installed = CountDownLatch(1)
        main.post {
            MainThreadCrashGuard.install({ t, e ->
                caught.set(t to e)
                handled.countDown()
            }, end = {
                ended.incrementAndGet()
                endedOnce.countDown()
            })
            installed.countDown()
        }
        assertTrue(installed.await(10, TimeUnit.SECONDS))
        val marker = "guard-probe-" + System.nanoTime()
        main.post { throw IllegalStateException(marker) }

        assertTrue("the guard's handler got nothing", handled.await(10, TimeUnit.SECONDS))
        val (thread, error) = caught.get()
        assertSame(Looper.getMainLooper().thread, thread)
        assertEquals(marker, error.message)
        // end runs on the main thread after the handler returns, so wait for it (it raced the check before).
        assertTrue("end never ran", endedOnce.await(10, TimeUnit.SECONDS))
        assertEquals(1, ended.get())

        // The main thread goes on running messages.
        val after = CountDownLatch(1)
        main.post { after.countDown() }
        assertTrue(after.await(10, TimeUnit.SECONDS))

        // Android's runtime never saw it: no FATAL EXCEPTION, no trace with the marker (an app reads its own logcat).
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "brief")).inputStream.bufferedReader().readText()
        assertFalse("Android logged the throw", log.contains(marker))
    }
}
