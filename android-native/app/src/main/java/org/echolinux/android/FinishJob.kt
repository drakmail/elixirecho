package org.echolinux.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build

/**
 * Asks Android not to stop the process for a few minutes after the user has left Echo. All the work
 * stays in EchoModel. A job that starts without it has nothing to do.
 */
class FinishJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean = synchronized(lock) {
        if (stop == null) return false
        running = this to params
        true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val action = synchronized(lock) { stop.also { forget() } }
        action?.invoke()
        return false
    }

    internal companion object {
        private const val ID = 1
        private val lock = Any()
        private var stop: (() -> Unit)? = null
        private var running: Pair<FinishJob, JobParameters>? = null

        /** Android has started the job, so the process keeps running. */
        val active
            get() = synchronized(lock) { running != null }

        private fun forget() {
            stop = null
            running = null
        }

        /** [stopped] is called if Android wants to end the work early. */
        fun begin(ctx: Context, stopped: () -> Unit) {
            synchronized(lock) { stop = stopped }
            val job =
                JobInfo.Builder(ID, ComponentName(ctx, FinishJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .apply { if (Build.VERSION.SDK_INT >= 31) setExpedited(true) }
                    .build()
            // Without a job Echo works until Android freezes the process.
            runCatching { ctx.getSystemService(JobScheduler::class.java).schedule(job) }
        }

        fun end(ctx: Context) {
            val job = synchronized(lock) {
                if (stop == null) return
                running.also { forget() }
            }
            if (job != null) job.first.jobFinished(job.second, false)
            else runCatching { ctx.getSystemService(JobScheduler::class.java).cancel(ID) }
        }
    }
}
