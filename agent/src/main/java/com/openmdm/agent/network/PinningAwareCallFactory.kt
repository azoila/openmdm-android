package com.openmdm.agent.network

import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Retrofit call factory that picks the pinned client normally and the
 * same client without pins while [PinningOverride] is active. The choice
 * is made per call, so a verified FCM order takes effect immediately
 * without rebuilding the Hilt graph.
 *
 * Both clients share interceptors, timeouts and the connection pool.
 * OkHttp keys pooled connections by address, which includes the
 * certificate pinner, so a connection opened without pins is never
 * reused for a pinned call.
 */
class PinningAwareCallFactory(
    private val pinned: OkHttpClient,
    private val override: PinningOverride,
) : Call.Factory {

    private val unpinned: OkHttpClient by lazy {
        pinned.newBuilder().certificatePinner(CertificatePinner.DEFAULT).build()
    }

    override fun newCall(request: Request): Call =
        if (override.isActive()) unpinned.newCall(request) else pinned.newCall(request)
}
