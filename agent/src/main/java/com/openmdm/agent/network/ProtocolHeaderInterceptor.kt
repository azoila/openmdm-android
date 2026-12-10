package com.openmdm.agent.network

import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stamps every outbound request with the agent wire-protocol version
 * header `X-Openmdm-Protocol: 2`, opting this build into the envelope
 * response shape served by `@openmdm/hono@0.3.0` and later.
 *
 * Older server deployments that don't recognize the header simply
 * ignore it and serve the legacy v1 shape — which this APK no longer
 * parses. Keep that in mind during rollout: the server side must be
 * able to emit v2 envelopes before this APK is shipped to the fleet.
 *
 * The header value must stay in sync with `@openmdm/core`'s
 * `AGENT_PROTOCOL_V2` constant (current value: `"2"`).
 */
@Singleton
class ProtocolHeaderInterceptor @Inject constructor() : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
            .newBuilder()
            .header(HEADER_NAME, PROTOCOL_VERSION)
            .build()
        return chain.proceed(request)
    }

    companion object {
        const val HEADER_NAME = "X-Openmdm-Protocol"
        const val PROTOCOL_VERSION = "2"
    }
}
