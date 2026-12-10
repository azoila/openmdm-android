package com.openmdm.agent.signals

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log

/**
 * Calls [onChange] when the device's default network becomes a different
 * one (Wi-Fi to cellular, a new cellular attach) or its addresses change.
 * Those are the moments an open socket dies without an error.
 *
 * Android reports the current network once on registration; that is the
 * starting point, not a change.
 */
class NetworkChangeWatcher(
    private val connectivity: ConnectivityManager,
    private val onChange: () -> Unit,
) {

    constructor(context: Context, onChange: () -> Unit) : this(
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager,
        onChange,
    )

    private val tracker = DefaultNetworkTracker(onChange)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = tracker.available(network.toString())

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            tracker.addresses(network.toString(), linkProperties.linkAddresses.map { it.toString() }.toSet())
    }

    private var registered = false

    @Synchronized
    fun start() {
        if (registered) return
        try {
            connectivity.registerDefaultNetworkCallback(callback)
            registered = true
        } catch (e: RuntimeException) {
            // SecurityException or the per-app callback limit: keepalive still covers it.
            Log.w(TAG, "Cannot watch network changes: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        registered = false
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            // Already unregistered.
        }
        tracker.reset()
    }

    private companion object {
        const val TAG = "OpenMDM.Signals"
    }
}

/** The decision part of [NetworkChangeWatcher], by network id and addresses. */
internal class DefaultNetworkTracker(private val onChange: () -> Unit) {
    private var network: String? = null
    private var addresses: Set<String>? = null

    @Synchronized
    fun available(id: String) {
        val previous = network
        if (previous == id) return
        network = id
        addresses = null
        if (previous != null) onChange()
    }

    @Synchronized
    fun addresses(id: String, current: Set<String>) {
        if (id != network) return
        val previous = addresses
        addresses = current
        if (previous != null && previous != current) onChange()
    }

    @Synchronized
    fun reset() {
        network = null
        addresses = null
    }
}
