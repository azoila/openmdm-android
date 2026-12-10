package com.openmdm.agent.signals

import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.network.PinningOverride
import com.openmdm.library.network.ServerCertificatePinner
import kotlinx.coroutines.CancellationException
import okhttp3.CertificatePinner
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Fetches signal tickets and decides what each server answer means for the
 * loop: listen, stop, or try again later.
 */
class SignalTicketSource(
    private val api: MDMApi,
    private val repository: MDMRepository,
) {

    suspend fun fetch(): SignalChannel.TicketResult {
        val state = try {
            repository.getEnrollmentState()
        } catch (e: Exception) {
            return SignalChannel.TicketResult.Unavailable("enrollment state unreadable: ${e.message}")
        }
        val token = state.token
        // Nothing to listen for until the device is enrolled; enrollment restarts the channel.
        if (!state.isEnrolled || token == null) return SignalChannel.TicketResult.Off

        val response = try {
            api.getSignalTicket("Bearer $token")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SignalChannel.TicketResult.Unavailable("${e.javaClass.simpleName}: ${e.message}")
        }
        return interpret(response.code(), response.body())
    }

    companion object {
        internal fun interpret(
            httpStatus: Int,
            envelope: com.openmdm.agent.data.AgentEnvelope<com.openmdm.agent.data.SignalTicketResponse>?,
        ): SignalChannel.TicketResult {
            // A server older than the route: it has no channel.
            if (httpStatus == 404 && envelope == null) return SignalChannel.TicketResult.Off
            if (httpStatus !in 200..299 || envelope == null) {
                return SignalChannel.TicketResult.Unavailable("HTTP $httpStatus")
            }
            if (!envelope.ok) {
                return when (envelope.action) {
                    // The heartbeat owns unenrollment; this loop only stops.
                    "unenroll" -> SignalChannel.TicketResult.Off
                    // Token renewal and retries happen on the heartbeat path.
                    else -> SignalChannel.TicketResult.Unavailable("server asked to ${envelope.action}")
                }
            }
            val ticket = envelope.data?.ticket ?: return SignalChannel.TicketResult.Off
            return if (isUsable(ticket)) {
                SignalChannel.TicketResult.Granted(ticket)
            } else {
                SignalChannel.TicketResult.Off
            }
        }

        private fun isUsable(ticket: SignalTicket): Boolean {
            // Gson leaves missing fields null whatever the Kotlin types say.
            @Suppress("SENSELESS_COMPARISON")
            if (ticket.url == null || ticket.token == null || ticket.topics == null) return false
            val scheme = ticket.url.substringBefore("://", "").lowercase()
            return scheme in setOf("ws", "wss") && ticket.token.isNotEmpty() && ticket.topics.isNotEmpty()
        }
    }
}

/**
 * The HTTP client for one broker connection. It shares nothing with the API
 * client: no API interceptors, and only the broker host's own pins, so a
 * pinning mistake on one host cannot lock the device out of the other.
 */
object SignalBrokerClient {

    fun create(
        url: String,
        pinsByHost: Map<String, List<String>>,
        pinningOverride: PinningOverride?,
    ): OkHttpClient {
        val host = url.replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http").toHttpUrlOrNull()?.host
        val pinner: CertificatePinner? = host?.let { h ->
            pinsByHost[h]?.let { pins -> ServerCertificatePinner.create(host = h, pins = pins) }
        }
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // A WebSocket reads indefinitely; MQTT's keepalive detects a dead peer.
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .apply {
                // The signed FCM override that relaxes the API's pins relaxes
                // these too: a lockout must not leave the broker path closed.
                if (pinner != null && pinningOverride?.isActive() != true) certificatePinner(pinner)
            }
            .build()
    }
}
