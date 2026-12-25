package com.sdm.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper

// One persisted network constraint covers the whole queue. JobScheduler can
// start us in a fresh process, including when background FGS starts are barred.
internal const val WIFI_JOB = 17

private fun wifiJobInfo(context: Context): JobInfo {
    val builder = JobInfo.Builder(WIFI_JOB, ComponentName(context, WifiJob::class.java))
        .setPersisted(true)
    if (Build.VERSION.SDK_INT >= 28) {
        builder.setRequiredNetwork(NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build())
    } else {
        // Older JobScheduler versions cannot express transport. Recheck at dispatch.
        builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
    }
    return builder.build()
}

internal open class WifiQueue(context: Context) {
    private val info = wifiJobInfo(context)
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var watching = false
    private val recheck = Runnable { if (watching) Downloads.pump() }
    private var scheduled = scheduler.getPendingJob(WIFI_JOB) != null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
            // Signal strength and bandwidth changes do not affect eligibility.
            val link = n.takeIf { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            if (link == last) return
            last = link
            changed()
        }
        override fun onLost(n: Network) {
            last = null
            changed()
        }
        private fun changed() {
            main.removeCallbacks(recheck)
            main.post(recheck)
        }
    }

    open fun current(network: Network? = null): Network? {
        val link = network ?: cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(link) ?: return null
        return link.takeIf { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
    }

    // Fast path for the visible queue, plus loss detection while transferring.
    fun watch(enabled: Boolean) {
        if (enabled == watching) return
        if (enabled) cm.registerDefaultNetworkCallback(callback)
        else {
            cm.unregisterNetworkCallback(callback)
            main.removeCallbacks(recheck)
        }
        watching = enabled
    }

    fun schedule(needed: Boolean): Boolean {
        if (scheduled == needed) return true
        if (needed) {
            if (runCatching { scheduler.schedule(info) }.getOrNull() != JobScheduler.RESULT_SUCCESS) return false
        } else scheduler.cancel(WIFI_JOB)
        scheduled = needed
        return true
    }

    fun dispatched() { scheduled = false }
    fun rescheduled() { scheduled = true }
}

class WifiJob : JobService() {
    private var params: JobParameters? = null
    internal val network: Network?
        get() = if (Build.VERSION.SDK_INT >= 28) params?.network else null

    override fun onStartJob(params: JobParameters): Boolean {
        this.params = params
        Downloads.init(this)
        Downloads.jobStarted(this)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        this.params = null
        return Downloads.jobStopped(this)
    }

    internal fun finish(retry: Boolean) {
        val current = params ?: return
        params = null
        jobFinished(current, retry)
    }
}
