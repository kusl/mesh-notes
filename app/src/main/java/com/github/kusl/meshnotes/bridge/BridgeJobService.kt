package com.github.kusl.meshnotes.bridge

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.github.kusl.meshnotes.MeshNotesApp
import com.github.kusl.meshnotes.core.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class BridgeJobService : JobService() {
    private val log = Logger("BridgeJob")
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val container = (application as MeshNotesApp).container
        work = container.scope.launch {
            val done = try {
                !container.settings.current().bridgeOn || container.bridge.finishSending()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(e) { "Sending in the background failed" }
                false
            }
            log.i { if (done) "Nothing left to send" else "Records still wait; the system tries again later" }
            jobFinished(params, !done)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        log.i { "The system stopped the job" }
        work?.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 1
        private const val RETRY_MS = 10 * 60_000L

        fun schedule(context: Context) {
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, BridgeJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            try {
                context.getSystemService(JobScheduler::class.java)?.schedule(job)
            } catch (e: RuntimeException) {
                Logger("BridgeJob").w(e) { "The system refused the job; the next app start sends the rest" }
            }
        }
    }
}
