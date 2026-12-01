package com.davidlang.vehicleexpensesautomated.ui.experiment

import android.util.Log
import com.davidlang.vehicleexpensesautomated.ui.util.ProcessMemProbe
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * QA-only peak-memory sampler built on [ProcessMemProbe.snapshot] and `/proc/self/status` VmHWM.
 * Samples every [intervalMs] on a daemon thread around predictor load and inference.
 */
object ExperimentMemSampler {
    private const val TAG = "ExperimentMemSampler"
    private val samplerSeq = AtomicInteger(0)

    data class MemPeak(
        val preRssKb: Long,
        val peakRssKb: Long,
        val postRssKb: Long,
        val deltaPeakRssKb: Long,
        val peakPssKb: Int,
        val peakNativePssKb: Int,
        val minSysAvailKb: Long,
        val vmHwmKb: Long,
    ) {
        fun formatHtml(): String {
            val peakRssMb = if (peakRssKb >= 0) "%.1f".format(peakRssKb / 1024.0) else "N/A"
            val deltaMb = if (deltaPeakRssKb >= 0) "%.1f".format(deltaPeakRssKb / 1024.0) else "N/A"
            val pssMb = if (peakPssKb >= 0) "%.1f".format(peakPssKb / 1024.0) else "N/A"
            val natPssMb = if (peakNativePssKb >= 0) "%.1f".format(peakNativePssKb / 1024.0) else "N/A"
            return "peak RSS=${peakRssMb}MB (+Δ${deltaMb}MB) · nativePSS=${natPssMb}MB · PSS=${pssMb}MB"
        }

        fun toJson(): JSONObject = JSONObject()
            .put("pre_rss_kb", preRssKb)
            .put("peak_rss_kb", peakRssKb)
            .put("post_rss_kb", postRssKb)
            .put("delta_peak_rss_kb", deltaPeakRssKb)
            .put("peak_pss_kb", peakPssKb)
            .put("peak_native_pss_kb", peakNativePssKb)
            .put("min_sys_avail_kb", minSysAvailKb)
            .put("vm_hwm_kb", vmHwmKb)
    }

    fun readVmHwmKb(): Long {
        try {
            File("/proc/self/status").bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("VmHWM:")) {
                        return line.substring(6).trim().substringBefore(' ').toLongOrNull() ?: -1L
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return -1L
    }

    /**
     * Measures memory around [block], sampling every [intervalMs] on a daemon thread.
     */
    fun <T> measure(
        tag: String,
        intervalMs: Long = 100L,
        onLog: ((String) -> Unit)? = null,
        block: () -> T,
    ): Pair<T, MemPeak> {
        val id = samplerSeq.incrementAndGet()
        val label = "$tag#$id"
        val preSnap = ProcessMemProbe.snapshot()
        val preRss = preSnap.vmRssKb
        var peakRss = preRss
        var peakPss = preSnap.pssKb
        var peakNativePss = preSnap.nativePssKb
        var minSysAvail = preSnap.memAvailableKb

        val stop = AtomicBoolean(false)
        val sampler = Thread({
            while (!stop.get()) {
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (stop.get()) break
                val s = ProcessMemProbe.snapshot()
                if (s.vmRssKb > peakRss) peakRss = s.vmRssKb
                if (s.pssKb > peakPss) peakPss = s.pssKb
                if (s.nativePssKb > peakNativePss) peakNativePss = s.nativePssKb
                if (minSysAvail < 0 || (s.memAvailableKb in 0 until minSysAvail)) {
                    minSysAvail = s.memAvailableKb
                }
            }
        }, "mem-sampler-$id")
        sampler.isDaemon = true
        sampler.start()

        val res = try {
            block()
        } finally {
            stop.set(true)
            sampler.interrupt()
            try {
                sampler.join(2_000L)
            } catch (_: InterruptedException) {
            }
        }

        val postSnap = ProcessMemProbe.snapshot()
        if (postSnap.vmRssKb > peakRss) peakRss = postSnap.vmRssKb
        if (postSnap.pssKb > peakPss) peakPss = postSnap.pssKb
        if (postSnap.nativePssKb > peakNativePss) peakNativePss = postSnap.nativePssKb
        if (minSysAvail < 0 || (postSnap.memAvailableKb in 0 until minSysAvail)) {
            minSysAvail = postSnap.memAvailableKb
        }

        val deltaRss = if (preRss >= 0 && peakRss >= preRss) peakRss - preRss else 0L
        val vmHwm = readVmHwmKb()

        val memPeak = MemPeak(
            preRssKb = preRss,
            peakRssKb = peakRss,
            postRssKb = postSnap.vmRssKb,
            deltaPeakRssKb = deltaRss,
            peakPssKb = peakPss,
            peakNativePssKb = peakNativePss,
            minSysAvailKb = minSysAvail,
            vmHwmKb = vmHwm,
        )
        val logLine = "MEM_PEAK $label ${memPeak.formatHtml()} vmHwm=${vmHwm}KB"
        onLog?.invoke(logLine)
        Log.i(TAG, logLine)
        return Pair(res, memPeak)
    }
}
