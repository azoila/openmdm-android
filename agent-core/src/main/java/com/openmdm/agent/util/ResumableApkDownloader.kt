package com.openmdm.agent.util

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads an APK so an interrupted transfer continues instead of starting over.
 *
 * Screens lose power whenever the car is turned off and run on metered SIMs, so
 * restarting a 22 MB APK after every interruption wastes data. Bytes go to a
 * `.part` file named after the APK's hash, so a retry or a new command for the
 * same APK picks up the same file across reboots.
 *
 * Without a hash nothing can prove the kept bytes belong to this APK, so the
 * download always starts from zero.
 */
class ResumableApkDownloader(
    private val partDir: File,
    private val maxAttempts: Int = 3,
    private val initialBackoffMs: Long = 2000L
) {
    /**
     * Downloads [url] to [destination]. The caller must verify [expectedSha256]
     * afterwards: that check is what catches a corrupted resume, and since the
     * `.part` was renamed by then, a mismatch never leaves bad bytes to resume from.
     */
    @Synchronized
    fun download(url: String, packageName: String, expectedSha256: String?, destination: File) {
        partDir.mkdirs()
        val hash = expectedSha256?.lowercase()
        val part = File(partDir, "${packageName}_${hash ?: "nohash"}.part")

        // An older target's bytes will never be used again.
        partDir.listFiles { file -> file.name.substringBeforeLast('_') == packageName && file != part }
            ?.forEach { it.delete() }
        if (hash == null) part.delete()
        // Only here: retries below keep what this run wrote, which no power cut has touched.
        trimUnsyncedTail(part)

        var lastError: IOException? = null
        for (attempt in 1..maxAttempts) {
            try {
                transfer(url, part)
                destination.delete()
                if (!part.renameTo(destination)) {
                    throw IOException("Could not move ${part.name} to ${destination.name}")
                }
                return
            } catch (e: IOException) {
                lastError = e
                android.util.Log.w("OpenMDM", "APK download attempt $attempt/$maxAttempts failed: ${e.message}")
                if (hash == null) part.delete()
                if (attempt < maxAttempts) {
                    Thread.sleep(initialBackoffMs * (1L shl (attempt - 1)))
                }
            }
        }
        throw lastError ?: IOException("Download failed after $maxAttempts attempts")
    }

    private fun transfer(url: String, part: File) {
        val resumeFrom = part.length()

        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            // A compressed response has no byte offsets to resume from.
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (resumeFrom > 0) {
                connection.setRequestProperty("Range", "bytes=$resumeFrom-")
            }

            val responseCode = connection.responseCode
            val append = when (responseCode) {
                HttpURLConnection.HTTP_OK -> false
                HttpURLConnection.HTTP_PARTIAL -> {
                    if (rangeStart(connection.getHeaderField("Content-Range")) != resumeFrom) {
                        part.delete()
                        throw IOException("Server returned an unexpected range for $resumeFrom")
                    }
                    true
                }
                416 -> {
                    part.delete()
                    throw IOException("Server rejected range from $resumeFrom")
                }
                else -> throw IOException("HTTP $responseCode downloading APK from $url")
            }

            val remaining = connection.contentLengthLong
            android.util.Log.i(
                "OpenMDM",
                "Downloading APK: ${remaining / 1024}KB, resuming from ${if (append) resumeFrom / 1024 else 0}KB"
            )

            val received = connection.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    var unsynced = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        total += read
                        unsynced += read
                        if (unsynced >= SYNC_INTERVAL_BYTES) {
                            output.fd.sync()
                            unsynced = 0
                        }
                    }
                    output.fd.sync()
                    total
                }
            }
            if (remaining >= 0 && received != remaining) {
                throw IOException("Connection closed after $received of $remaining bytes")
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A power cut can leave garbage after the last sync, so those bytes are
     * dropped and fetched again rather than trusted.
     */
    private fun trimUnsyncedTail(part: File) {
        if (!part.exists()) return
        val keep = (part.length() - SYNC_INTERVAL_BYTES).coerceAtLeast(0)
        RandomAccessFile(part, "rw").use { it.setLength(keep) }
    }

    private fun rangeStart(contentRange: String?): Long? =
        contentRange?.substringAfter("bytes ", "")?.substringBefore('-')?.trim()?.toLongOrNull()

    companion object {
        const val SYNC_INTERVAL_BYTES = 256 * 1024L
    }
}
