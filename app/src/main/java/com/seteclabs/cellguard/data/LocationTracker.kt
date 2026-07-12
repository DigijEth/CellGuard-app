package com.seteclabs.cellguard.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Thin wrapper over the framework [LocationManager] (GPS + network providers,
 * no Google Play Services). Holds the most recent fix and derives a coarse
 * "traveling" signal from GPS speed, which the survey logger uses to know the
 * user is driving around and should keep updating the location-tagged log.
 */
class LocationTracker(context: Context) {

    private val appCtx = context.applicationContext
    private val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    @Volatile
    var last: Location? = null
        private set

    private val listener = LocationListener { loc ->
        // Keep the more accurate / newer fix.
        val prev = last
        if (prev == null || loc.time >= prev.time) last = loc
    }

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun start() {
        if (!hasPermission()) return
        try {
            val looper = Looper.getMainLooper()
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, MIN_TIME_MS, MIN_DIST_M, listener, looper)
                    lm.getLastKnownLocation(p)?.let { if (last == null || it.time > last!!.time) last = it }
                }
            }
        } catch (_: SecurityException) {
        }
    }

    fun stop() {
        try {
            lm.removeUpdates(listener)
        } catch (_: SecurityException) {
        }
    }

    /** True when GPS reports movement above walking pace (~5 mph) — i.e. driving. */
    val traveling: Boolean
        get() = (last?.takeIf { it.hasSpeed() }?.speed ?: 0f) >= MOVING_SPEED_MPS

    companion object {
        private const val MIN_TIME_MS = 4_000L
        private const val MIN_DIST_M = 0f
        private const val MOVING_SPEED_MPS = 2.2f // ~5 mph
    }
}
