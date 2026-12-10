package com.openmdm.agent.util

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * `gpsProbe` custom command (agent 1.16+): turns the GPS engine on for a few
 * seconds and reports what the receiver actually sees.
 *
 * Built for a field unit (Oct 2026): location mode on, GPS provider enabled,
 * permission granted, the kiosk app requesting GPS since 1.19 — and no fix since
 * 10-10. Satellites are the deciding evidence:
 * - no satellites / no NMEA at all → receiver or antenna dead/disconnected
 * - satellites with weak signal (CN0 < ~20 dB-Hz) → antenna placement
 * - strong satellites but no fix → software/time problem, not hardware
 */
object GpsProbe {

    const val DEFAULT_SECONDS = 90
    const val MAX_SECONDS = 300
    private const val MAX_NMEA_SAMPLES = 40

    @SuppressLint("MissingPermission")
    suspend fun run(context: Context, seconds: Int): Map<String, Any?> {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return mapOf("error" to "LocationManager unavailable")
        if (!lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
            return mapOf("error" to "No gps provider on this device", "providers" to lm.allProviders)
        }

        val lock = Any()
        val startedAt = SystemClock.elapsedRealtime()
        var engineStarted = false
        var engineStopped = false
        var ttffMs: Int? = null
        var statusUpdates = 0
        var maxSatellites = 0
        var maxUsedInFix = 0
        // Best CN0 seen per satellite ("constellation:svid" → dB-Hz).
        val bestCn0 = HashMap<String, Float>()
        var nmeaCount = 0
        val nmeaSentenceTypes = HashMap<String, Int>()
        val nmeaSamples = ArrayList<String>()
        var fixes = 0
        var lastFix: Location? = null
        var firstFixAfterMs: Long? = null

        val thread = HandlerThread("GpsProbe").apply { start() }
        val handler = Handler(thread.looper)

        val gnssCallback = object : GnssStatus.Callback() {
            override fun onStarted() { synchronized(lock) { engineStarted = true } }
            override fun onStopped() { synchronized(lock) { engineStopped = true } }
            override fun onFirstFix(ttffMillis: Int) { synchronized(lock) { ttffMs = ttffMillis } }
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                synchronized(lock) {
                    statusUpdates++
                    var used = 0
                    for (i in 0 until status.satelliteCount) {
                        val key = "${constellationName(status.getConstellationType(i))}:${status.getSvid(i)}"
                        val cn0 = status.getCn0DbHz(i)
                        if (cn0 > (bestCn0[key] ?: -1f)) bestCn0[key] = cn0
                        if (status.usedInFix(i)) used++
                    }
                    maxSatellites = maxOf(maxSatellites, status.satelliteCount)
                    maxUsedInFix = maxOf(maxUsedInFix, used)
                }
            }
        }

        val nmeaListener = OnNmeaMessageListener { message, _ ->
            synchronized(lock) {
                nmeaCount++
                val type = message.substringBefore(',').trim()
                nmeaSentenceTypes[type] = (nmeaSentenceTypes[type] ?: 0) + 1
                // Keep the first few of each kind: GSV (satellites), GGA/RMC (fix state).
                if (nmeaSamples.size < MAX_NMEA_SAMPLES && (nmeaSentenceTypes[type] ?: 0) <= 4) {
                    nmeaSamples.add(message.trim().take(120))
                }
            }
        }

        val locationListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                synchronized(lock) {
                    fixes++
                    lastFix = location
                    if (firstFixAfterMs == null) firstFixAfterMs = SystemClock.elapsedRealtime() - startedAt
                }
            }
            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }

        val errors = ArrayList<String>()
        try {
            try { lm.registerGnssStatusCallback(gnssCallback, handler) } catch (e: Exception) { errors.add("gnssStatus: ${e.message}") }
            try { lm.addNmeaListener(nmeaListener, handler) } catch (e: Exception) { errors.add("nmea: ${e.message}") }
            // The request is what turns the engine on; the callbacks only listen.
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, thread.looper)
            delay(seconds.coerceIn(10, MAX_SECONDS) * 1000L)
        } finally {
            try { lm.removeUpdates(locationListener) } catch (_: Exception) { }
            try { lm.unregisterGnssStatusCallback(gnssCallback) } catch (_: Exception) { }
            try { lm.removeNmeaListener(nmeaListener) } catch (_: Exception) { }
            thread.quitSafely()
        }

        synchronized(lock) {
            val cn0s = bestCn0.values.sortedDescending()
            return linkedMapOf(
                "durationSec" to seconds.coerceIn(10, MAX_SECONDS),
                "gpsEnabled" to lm.isProviderEnabled(LocationManager.GPS_PROVIDER),
                "engineStarted" to engineStarted,
                "engineStopped" to engineStopped,
                "statusUpdates" to statusUpdates,
                "satellitesSeen" to bestCn0.size,
                "maxSatellitesAtOnce" to maxSatellites,
                "maxUsedInFix" to maxUsedInFix,
                "bestCn0" to cn0s.take(12).map { Math.round(it * 10) / 10.0 },
                "satellitesAbove25dbHz" to cn0s.count { it >= 25f },
                "ttffMs" to ttffMs,
                "fixes" to fixes,
                "firstFixAfterMs" to firstFixAfterMs,
                "lastFix" to lastFix?.let {
                    mapOf("latitude" to it.latitude, "longitude" to it.longitude, "accuracy" to it.accuracy)
                },
                "nmeaCount" to nmeaCount,
                "nmeaSentenceTypes" to nmeaSentenceTypes.toSortedMap(),
                "nmeaSamples" to nmeaSamples,
                "errors" to errors.ifEmpty { null },
                "deviceClock" to System.currentTimeMillis()
            )
        }
    }

    private fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
        GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        else -> "OTHER"
    }
}
