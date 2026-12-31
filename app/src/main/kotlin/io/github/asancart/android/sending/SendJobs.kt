package io.github.asancart.android.sending

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import io.github.asancart.android.AsancartApp
import io.github.asancart.android.core.time.DeviceClock
import java.time.Duration
import java.util.Collections

/**
 * The JobScheduler jobs that wake the app to send (T4.4): the framework's scheduler, no Google Play
 * Services (REQ-APP-041). Persisted, so they survive a reboot (RECEIVE_BOOT_COMPLETED), and they need
 * a network, so they wait out airplane mode and run when the network returns (REQ-APP-013).
 *
 * Any network, also one Android could not validate (T4.56): it validates by reaching Google's servers, and
 * the target can be reached where those can't. `setRequiredNetworkType` waits for a validated one, for
 * ever if need be. Before Android 9 there is no other condition, so there the job has none: without a
 * network it fails at once and backs off.
 *
 * Replacing or cancelling a job that runs stops it (T4.35 found that with ACRA's), and a job that just
 * started this process runs before the app hears of it. So there are two ids: the next wake-up goes to
 * an id that can't be running, and is set before the running job ends. There is no moment without a
 * wake-up that the app asked for, whenever the process ends. An extra wake-up finds nothing due.
 */
open class SendJobs(private val context: Context, private val clock: DeviceClock = AndroidDeviceClock(context)) {
    private val running = HashSet<Int>()

    /** Ids whose run ended in this process: the scheduler may still list the job for a moment. */
    private val ended = HashSet<Int>()

    private val scheduler: JobScheduler? get() = context.getSystemService(JobScheduler::class.java)

    /** Wake the app after [delay] (null: nothing to wake for), once a network is up. */
    @Synchronized
    open fun set(delay: Duration?) {
        val s = scheduler ?: return
        val waiting = JOB_IDS.filter { state(s, it) is State.Waiting }
        if (delay == null) {
            waiting.forEach(s::cancel)
            return
        }
        // Set for about that time already: leave it, so a run of kicks doesn't write it again and again.
        val keep = waiting.firstOrNull { (state(s, it) as? State.Waiting)?.left?.minus(delay)?.abs()?.let { d -> d < SAME } == true }
        val id = keep ?: waiting.firstOrNull() ?: freeId(s) ?: return
        if (keep == null) schedule(s, id, delay)
        waiting.filter { it != id }.forEach(s::cancel)
    }

    /** Wake the app within [delay]: a wake-up that comes sooner stays. */
    @Synchronized
    open fun ensure(delay: Duration) {
        val s = scheduler ?: return
        if (JOB_IDS.any { id -> (state(s, id) as? State.Waiting)?.let { it.left <= delay.plus(SAME) } == true }) return
        set(delay)
    }

    @Synchronized
    open fun started(id: Int) {
        running += id
        ended -= id
    }

    /** The job's run ended; call it before `jobFinished`. */
    @Synchronized
    open fun finished(id: Int) {
        running -= id
        ended += id
    }

    private sealed interface State {
        data object Free : State

        /** Its time is still to come, so it isn't running or about to. */
        data class Waiting(val left: Duration) : State

        /** Running, due (maybe starting this very moment), or kept from before a reboot. */
        data class MaybeRunning(val due: Boolean) : State
    }

    private fun state(s: JobScheduler, id: Int): State {
        if (id in running) return State.MaybeRunning(due = false)
        val job = s.getPendingJob(id) ?: return State.Free
        if (id in ended) return State.Free
        val now = clock.now()
        if (job.extras.getInt(BOOT, Int.MIN_VALUE) != now.boot) return State.MaybeRunning(due = false)
        val left = Duration.ofMillis(job.extras.getLong(DUE) - now.elapsedMs)
        return if (left > MARGIN) State.Waiting(left) else State.MaybeRunning(due = true)
    }

    /** An id for a new job when none waits. */
    private fun freeId(s: JobScheduler): Int? {
        val states = JOB_IDS.associateWith { state(s, it) }
        states.entries.firstOrNull { it.value is State.Free }?.let { return it.key }
        // Both may be running. One that is due wakes the app as soon as there is a network, and its run
        // sets the next. Else replace one kept from before a reboot: when it goes off isn't known.
        if (states.any { (it.value as State.MaybeRunning).due }) return null
        return JOB_IDS.firstOrNull { it !in running }
    }

    private fun schedule(s: JobScheduler, id: Int, delay: Duration) {
        val now = clock.now()
        val job = JobInfo.Builder(id, ComponentName(context, SendJobService::class.java))
            .setPersisted(true)
            .setMinimumLatency(delay.toMillis().coerceAtLeast(0))
            .setExtras(PersistableBundle().apply {
                putLong(DUE, now.elapsedMs + delay.toMillis())
                putInt(BOOT, now.boot)
            })
            .apply { if (Build.VERSION.SDK_INT >= 28) setRequiredNetwork(ANY_NETWORK) }
            .build()
        if (s.schedule(job) == JobScheduler.RESULT_SUCCESS) ended -= id
    }

    companion object {
        val JOB_IDS = listOf(4_004, 4_005)

        /** Internet, through a VPN too. */
        private val ANY_NETWORK: NetworkRequest by lazy {
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        }
        private const val DUE = "due_elapsed_ms"
        private const val BOOT = "boot"
        private val SAME: Duration = Duration.ofSeconds(5)

        /** A job this close to its time may start while it is being replaced. */
        private val MARGIN: Duration = Duration.ofSeconds(1)
    }
}

/** Runs [SendingService.runDue] when one of [SendJobs]' jobs fires. The work goes on in the app's process. */
class SendJobService : JobService() {
    private val active = Collections.synchronizedSet(HashSet<JobParameters>())

    override fun onStartJob(params: JobParameters): Boolean {
        val container = (application as AsancartApp).container
        container.sendJobs.started(params.jobId)
        active += params
        // Before the run gets its turn: the system may stop this job, or end the process, until then.
        container.sending.guard()
        // The daily wake-up for new templates too (REQ-APP-003); most times there is nothing to do.
        val templates = container.capture.refreshTemplatesIfDue()
        container.sending.kick().invokeOnCompletion {
            templates.invokeOnCompletion {
                // A stopped job isn't finished again: its id may belong to a new one by now.
                if (active.remove(params)) {
                    container.sendJobs.finished(params.jobId)
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    /**
     * The system stopped it (the network went, or it ran too long). The run goes on while the process
     * lives; its start already set the next wake-up, so this job isn't needed again.
     */
    override fun onStopJob(params: JobParameters): Boolean {
        if (active.remove(params)) (application as AsancartApp).container.sendJobs.finished(params.jobId)
        return false
    }
}
