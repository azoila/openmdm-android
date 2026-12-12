package com.openmdm.agent.util

import com.openmdm.agent.OpenMdmAgent
import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import com.openmdm.agent.kiosk.KioskApps
import java.io.File

/**
 * Read-only device snapshot for the `diagnostics` / `collectLogs` custom
 * commands (agent 1.15+).
 *
 * Built for a production fleet investigation (Oct 2026): screens lost GPS
 * and kiosk apps restarted in loops, and nothing on the server could tell location-mode-off
 * from a dead antenna, or a full disk from a crash. Every field here answers
 * one of those questions without touching the device. Unreadable fields are
 * simply left out.
 */
object AgentDiagnostics {

    const val MAX_LOG_LINES = 400
    const val MAX_LOG_CHARS = 48 * 1024

    fun snapshot(context: Context): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        fun put(key: String, block: () -> Any?) {
            try {
                block()?.let { out[key] = it }
            } catch (e: Exception) {
                // Field unreadable on this device: leave it out.
            }
        }

        put("agentVersion") { OpenMdmAgent.versionName }
        put("sdk") { Build.VERSION.SDK_INT }
        put("model") { "${Build.MANUFACTURER} ${Build.MODEL}" }
        put("uptimeMs") { SystemClock.elapsedRealtime() }
        put("deviceClock") { System.currentTimeMillis() }
        put("bootId") { File("/proc/sys/kernel/random/boot_id").readText().trim() }

        put("location") { location(context) }
        put("storage") { storage(context) }
        put("memory") { memory(context) }
        put("kioskApps") { kioskApps(context) }
        put("build") { build(context) }
        // Legacy key: earlier servers and dashboards read the same list as "players".
        put("players") { kioskApps(context) }
        return out
    }

    /** The agent's own logcat (Android filters by uid; no extra permission). */
    fun ownLogcat(): String = try {
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "threadtime", "-t", MAX_LOG_LINES.toString()
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        output.takeLast(MAX_LOG_CHARS)
    } catch (e: Exception) {
        "logcat unavailable: ${e.javaClass.simpleName}: ${e.message}"
    }

    @SuppressLint("MissingPermission")
    private fun location(context: Context): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        @Suppress("DEPRECATION")
        try {
            // 0=off, 1=sensors only, 2=battery saving, 3=high accuracy
            out["mode"] = Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE)
        } catch (e: Exception) { }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return out
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                out["${provider}Enabled"] = lm.isProviderEnabled(provider)
            } catch (e: Exception) { }
            try {
                lm.getLastKnownLocation(provider)?.let { fix ->
                    out["${provider}LastFix"] = mapOf(
                        "latitude" to fix.latitude,
                        "longitude" to fix.longitude,
                        "accuracy" to fix.accuracy,
                        "time" to fix.time,
                        "ageMs" to (System.currentTimeMillis() - fix.time)
                    )
                }
            } catch (e: Exception) { }
        }
        try {
            out["providers"] = lm.allProviders
        } catch (e: Exception) { }
        return out
    }

    private fun storage(context: Context): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        try {
            val data = StatFs(Environment.getDataDirectory().absolutePath)
            out["dataFreeBytes"] = data.availableBytes
            out["dataTotalBytes"] = data.totalBytes
        } catch (e: Exception) { }
        try {
            val ext = StatFs(Environment.getExternalStorageDirectory().absolutePath)
            out["externalFreeBytes"] = ext.availableBytes
            out["externalTotalBytes"] = ext.totalBytes
        } catch (e: Exception) { }
        return out
    }

    private fun memory(context: Context): Map<String, Any?> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return mapOf(
            "availBytes" to info.availMem,
            "totalBytes" to info.totalMem,
            "lowMemory" to info.lowMemory,
            "thresholdBytes" to info.threshold
        )
    }

    /**
     * How the system image is signed. Builds signed with the public AOSP test
     * keys let any app signed with that platform key run as the system user,
     * which matters both for what a fleet tool can do and for device security.
     */
    private fun build(context: Context): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>(
            "type" to Build.TYPE,
            "tags" to Build.TAGS,
            "fingerprint" to Build.FINGERPRINT
        )
        try {
            @Suppress("DEPRECATION")
            @SuppressLint("PackageManagerGetSignatures")
            val info = context.packageManager.getPackageInfo("android", PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            val cert = info.signatures?.firstOrNull()?.toByteArray()
            if (cert != null) {
                val sha = sha256Hex(cert)
                out["platformCertSha256"] = sha
                out["platformCertIsAospTestKey"] = sha == AOSP_PLATFORM_TEST_CERT_SHA256
            }
        } catch (e: Exception) {
            // Unreadable: leave the certificate out.
        }
        return out
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** SHA-256 of AOSP's public build/target/product/security/platform.x509.pem. */
    internal const val AOSP_PLATFORM_TEST_CERT_SHA256 =
        "c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8"

    private fun kioskApps(context: Context): List<Map<String, Any?>> {
        val pm = context.packageManager
        return KioskApps.configured.packages.mapNotNull { pkg ->
            try {
                val info = pm.getPackageInfo(pkg, 0)
                @Suppress("DEPRECATION")
                val versionCode = info.versionCode
                mapOf(
                    "packageName" to pkg,
                    "versionName" to info.versionName,
                    "versionCode" to versionCode,
                    "lastUpdateTime" to info.lastUpdateTime,
                    "enabled" to info.applicationInfo?.enabled,
                    "fineLocationGranted" to
                        (pm.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, pkg) == PackageManager.PERMISSION_GRANTED)
                )
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }
    }
}
