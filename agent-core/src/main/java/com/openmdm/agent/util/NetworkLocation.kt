package com.openmdm.agent.util

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import com.openmdm.agent.receiver.MDMDeviceAdminReceiver
import kotlinx.coroutines.delay

/**
 * `networkLocation` custom command: reports, and optionally turns on, the
 * network location provider (cell towers / Wi-Fi).
 *
 * Built for a fleet where every unit reported location mode "high accuracy"
 * with the network provider disabled, so a unit whose GPS could not get a fix
 * had no fallback at all. Which write Android accepts from a device owner
 * depends on the API level and the ROM, so the command tries each one in turn,
 * records what happened, and stops at the first that enables the provider:
 *
 * 1. `toggleMode` — LOCATION_MODE sensors-only → high accuracy through
 *    DevicePolicyManager.setSecureSetting (device-owner allow-listed on API 23–27).
 * 2. `providersAllowed` — "+network" on LOCATION_PROVIDERS_ALLOWED through
 *    setSecureSetting (usually refused; recorded either way).
 * 3. `settingsApi` — Settings.Secure.setLocationProviderEnabled (needs
 *    WRITE_SECURE_SETTINGS; recorded either way).
 *
 * With the provider on, it asks for one network fix as proof. Without
 * `enable`, it only reports the state. It never turns GPS off.
 */
object NetworkLocation {

    const val FIX_TIMEOUT_MS = 30_000L
    private const val MODE_SETTLE_MS = 1_500L

    fun interface Step {
        /** Performs one write; throws on refusal. */
        fun run()
    }

    @SuppressLint("MissingPermission")
    suspend fun run(context: Context, enable: Boolean): Map<String, Any?> {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return mapOf("error" to "LocationManager unavailable")
        val before = state(context, lm)
        val out = linkedMapOf<String, Any?>("enable" to enable, "before" to before)
        if (!enable || before["networkEnabled"] == true) {
            val fix = if (before["networkEnabled"] == true) requestFix(lm) else null
            if (fix != null) out["fix"] = fix
            out["verdict"] = verdict(before, before, attempted = false, fix = fix)
            return out
        }

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = MDMDeviceAdminReceiver.getComponentName(context)
        val attempts = ArrayList<Map<String, Any?>>()
        var after = before
        for ((name, step) in steps(context, dpm, admin)) {
            val result = linkedMapOf<String, Any?>("step" to name)
            try {
                step.run()
                result["ok"] = true
            } catch (e: Exception) {
                result["ok"] = false
                result["error"] = "${e.javaClass.simpleName}: ${e.message}"
            }
            delay(MODE_SETTLE_MS)
            after = state(context, lm)
            result["networkEnabledAfter"] = after["networkEnabled"]
            attempts.add(result)
            if (after["networkEnabled"] == true) break
        }
        out["attempts"] = attempts
        out["after"] = after
        val fix = if (after["networkEnabled"] == true) requestFix(lm) else null
        if (fix != null) out["fix"] = fix
        out["verdict"] = verdict(before, after, attempted = true, fix = fix)
        return out
    }

    @Suppress("DEPRECATION")
    private fun steps(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
    ): List<Pair<String, Step>> = buildList {
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M..Build.VERSION_CODES.O_MR1) {
            add("toggleMode" to Step {
                dpm.setSecureSetting(admin, Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_SENSORS_ONLY.toString())
                Thread.sleep(MODE_SETTLE_MS)
                dpm.setSecureSetting(admin, Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_HIGH_ACCURACY.toString())
            })
        }
        add("providersAllowed" to Step {
            dpm.setSecureSetting(admin, Settings.Secure.LOCATION_PROVIDERS_ALLOWED,
                "+${LocationManager.NETWORK_PROVIDER}")
        })
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            add("settingsApi" to Step {
                Settings.Secure.setLocationProviderEnabled(context.contentResolver,
                    LocationManager.NETWORK_PROVIDER, true)
            })
        }
    }

    @Suppress("DEPRECATION")
    internal fun state(context: Context, lm: LocationManager): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        fun put(key: String, block: () -> Any?) {
            try {
                out[key] = block()
            } catch (e: Exception) {
                // Unreadable on this device: leave it out.
            }
        }
        put("mode") { Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE) }
        put("providersAllowed") {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED)
        }
        put("gpsEnabled") { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }
        put("networkEnabled") { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }
        put("providers") { lm.allProviders }
        put("networkProviderPackage") { networkProviderPackage(context) }
        put("googleLocationConsent") { gservicesValue(context, "network_location_opt_in") }
        return out
    }

    /** Package bound as the network location provider, when the ROM exposes it. */
    private fun networkProviderPackage(context: Context): String? {
        val intent = android.content.Intent("com.android.location.service.v3.NetworkLocationProvider")
        return context.packageManager.queryIntentServices(intent, 0)
            .map { it.serviceInfo.packageName }
            .distinct()
            .joinToString(",")
            .ifEmpty { null }
    }

    /** Reads a Google Services flag; null when the provider is absent or refuses. */
    private fun gservicesValue(context: Context, key: String): String? {
        val uri = Uri.parse("content://com.google.android.gsf.gservices")
        return context.contentResolver.query(uri, null, null, arrayOf(key), null)?.use { c ->
            if (c.moveToFirst() && c.columnCount >= 2) c.getString(1) else null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFix(lm: LocationManager): Map<String, Any?> {
        val thread = HandlerThread("NetworkLocationFix").apply { start() }
        val lock = Any()
        var fix: Location? = null
        val startedAt = SystemClock.elapsedRealtime()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                synchronized(lock) { if (fix == null) fix = location }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        return try {
            @Suppress("DEPRECATION")
            lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, thread.looper)
            while (SystemClock.elapsedRealtime() - startedAt < FIX_TIMEOUT_MS) {
                if (synchronized(lock) { fix } != null) break
                delay(500)
            }
            val got = synchronized(lock) { fix }
            if (got == null) {
                mapOf("got" to false, "waitedMs" to (SystemClock.elapsedRealtime() - startedAt))
            } else {
                mapOf(
                    "got" to true,
                    "afterMs" to (SystemClock.elapsedRealtime() - startedAt),
                    "latitude" to got.latitude,
                    "longitude" to got.longitude,
                    "accuracy" to got.accuracy,
                    "provider" to got.provider,
                )
            }
        } catch (e: Exception) {
            mapOf("got" to false, "error" to "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { lm.removeUpdates(listener) } catch (e: Exception) { }
            Handler(thread.looper).post { thread.quitSafely() }
        }
    }

    /** Plain-language reading of a run, kept pure for tests. */
    internal fun verdict(
        before: Map<String, Any?>,
        after: Map<String, Any?>,
        attempted: Boolean,
        fix: Map<String, Any?>?,
    ): String {
        val wasOn = before["networkEnabled"] == true
        val isOn = after["networkEnabled"] == true
        val gotFix = fix?.get("got") == true
        return when {
            wasOn && gotFix -> "Network location already on and working"
            wasOn -> "Network location already on, but no fix: provider or consent"
            !attempted -> "Network location off (report only)"
            isOn && gotFix -> "Network location turned on and working"
            isOn -> "Network location turned on, but no fix: provider or consent"
            after["networkProviderPackage"] == null -> "Off: no network location provider installed"
            else -> "Off: Android refused every write available to the agent"
        }
    }
}
