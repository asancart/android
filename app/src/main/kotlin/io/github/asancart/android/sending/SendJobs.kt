package io.github.asancart.android.sending

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.github.asancart.android.AsancartApp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one JobScheduler job that wakes the app to send (T4.4): the framework's scheduler, no Google
 * Play Services (REQ-APP-041). Persisted, so it survives a reboot (RECEIVE_BOOT_COMPLETED), and it
 * needs a network, so it waits out airplane mode and runs when the network returns (REQ-APP-013).
 *
 * Rescheduling a job while it runs stops it (T4.35 found that with ACRA's), so while the job runs
 * nothing reschedules it: its run schedules the next wake-up after it has finished.
 */
open class SendJobs(private val context: Context) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var scheduledAt: Instant? = null

    private val scheduler: JobScheduler? get() = context.getSystemService(JobScheduler::class.java)

    /** Wake the app at [at] (null: nothing to do), once a network is up. */
    open fun schedule(at: Instant?, now: Instant) {
        if (running.get()) return
        val s = scheduler ?: return
        if (at == null) {
            if (scheduledAt != null || s.getPendingJob(JOB_ID) != null) s.cancel(JOB_ID)
            scheduledAt = null
            return
        }
        val pending = s.getPendingJob(JOB_ID)
        // Already set for about that time: leave it, so a run of kicks doesn't push it back.
        if (pending != null && scheduledAt?.let { Duration.between(it, at).abs() < SAME } == true) return
        val delay = Duration.between(now, at).toMillis().coerceAtLeast(0)
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, SendJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setMinimumLatency(delay)
            .build()
        if (s.schedule(job) == JobScheduler.RESULT_SUCCESS) scheduledAt = at
    }

    fun started() = running.set(true)

    /** The job's run ended: [schedule] may replace it again. */
    open fun finished() {
        running.set(false)
        scheduledAt = null
    }

    companion object {
        const val JOB_ID = 4_004
        private val SAME: Duration = Duration.ofSeconds(5)
    }
}

/** Runs [SendingService.runDue] when [SendJobs]' job fires. The work goes on in the app's process. */
class SendJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val container = (application as AsancartApp).container
        container.sendJobs.started()
        container.sending.runFromJob { jobFinished(params, false) }
        return true
    }

    /** The system stopped it (the network went): the run ends on its own; its next wake-up is scheduled then. */
    override fun onStopJob(params: JobParameters): Boolean = false
}
