package com.davidlang.vehicleexpensesautomated.ui.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import androidx.core.util.Consumer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * One-shot device GPS for fill / trip / expense camera paths.
 * Never throws; returns null when permission missing, timed out, or fix unavailable.
 */
object CaptureLocation {
    private const val TAG = "CaptureLocation"
    private const val DEFAULT_TIMEOUT_MS = 2500L

    suspend fun captureLocationOrNull(
        context: Context,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Location? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!hasLocationPermission(appContext)) {
            Log.i(TAG, "No location permission; returning null")
            return@withContext null
        }
        val active = withTimeoutOrNull(timeoutMs) {
            tryActive(appContext)
        }
        val loc = active ?: tryLastKnown(appContext)
        if (loc != null) {
            Log.i(TAG, "Got fix lat=${loc.latitude} lon=${loc.longitude} provider=${loc.provider}")
        } else {
            Log.w(TAG, "No location fix within ${timeoutMs}ms (and no last known)")
        }
        loc
    }

    private fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private suspend fun tryActive(context: Context): Location? {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return null
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    add(LocationManager.FUSED_PROVIDER)
                }
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
            }.filter { provider ->
                try {
                    lm.isProviderEnabled(provider)
                } catch (_: Exception) {
                    false
                }
            }
            if (providers.isEmpty()) return null

            val signals = mutableListOf<CancellationSignal>()
            try {
                suspendCancellableCoroutine { cont ->
                    val done = AtomicBoolean(false)
                    val pendingCount = AtomicInteger(providers.size)
                    val executor = ContextCompat.getMainExecutor(context)

                    cont.invokeOnCancellation {
                        synchronized(signals) {
                            for (sig in signals) {
                                try { sig.cancel() } catch (_: Exception) {}
                            }
                        }
                    }

                    for (provider in providers) {
                        val signal = CancellationSignal()
                        synchronized(signals) {
                            signals.add(signal)
                        }
                        try {
                            LocationManagerCompat.getCurrentLocation(
                                lm,
                                provider,
                                signal,
                                executor,
                                Consumer { loc ->
                                    if (loc != null) {
                                        if (done.compareAndSet(false, true)) {
                                            synchronized(signals) {
                                                for (sig in signals) {
                                                    try { sig.cancel() } catch (_: Exception) {}
                                                }
                                            }
                                            if (cont.isActive) cont.resume(loc)
                                        }
                                    } else {
                                        if (pendingCount.decrementAndGet() == 0) {
                                            if (done.compareAndSet(false, true)) {
                                                if (cont.isActive) cont.resume(null)
                                            }
                                        }
                                    }
                                }
                            )
                        } catch (e: SecurityException) {
                            Log.w(TAG, "getCurrentLocation security exception for $provider: ${e.message}")
                            if (pendingCount.decrementAndGet() == 0) {
                                if (done.compareAndSet(false, true)) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "getCurrentLocation error for $provider: ${e.message}")
                            if (pendingCount.decrementAndGet() == 0) {
                                if (done.compareAndSet(false, true)) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        }
                    }
                }
            } finally {
                synchronized(signals) {
                    for (sig in signals) {
                        try { sig.cancel() } catch (_: Exception) {}
                    }
                }
            }
        // kept: failure stays on this call so the screen or caller can continue
        } catch (e: Exception) {
            Log.w(TAG, "Active location acquisition failed: ${e.message}")
            null
        }
    }

    private fun tryLastKnown(context: Context): Location? {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return null
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    add(LocationManager.FUSED_PROVIDER)
                }
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                add(LocationManager.PASSIVE_PROVIDER)
            }
            var best: Location? = null
            for (p in providers) {
                val enabled = try {
                    lm.isProviderEnabled(p)
                } catch (_: Exception) {
                    false
                }
                if (!enabled) continue
                val loc = try {
                    lm.getLastKnownLocation(p)
                // kept: failure stays on this call so the screen or caller can continue
                } catch (_: SecurityException) {
                    null
                // kept: failure stays on this call so the screen or caller can continue
                } catch (_: Exception) {
                    null
                } ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
            best
        // kept: failure stays on this call so the screen or caller can continue
        } catch (e: Exception) {
            Log.w(TAG, "LocationManager fallback failed: ${e.message}")
            null
        }
    }
}
