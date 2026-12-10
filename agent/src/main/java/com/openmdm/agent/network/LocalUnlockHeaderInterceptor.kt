package com.openmdm.agent.network

import com.openmdm.agent.unlock.LocalUnlockManager
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Tells the server which on-site unlock key this agent holds, on heartbeats
 * only. The server answers with the key when the id doesn't match (see
 * heartbeat-guard.ts). A Provider breaks the cycle
 * LocalUnlockManager → MDMApi → OkHttpClient → this interceptor.
 */
@Singleton
class LocalUnlockHeaderInterceptor @Inject constructor(
    private val manager: Provider<LocalUnlockManager>
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.encodedPath.endsWith("/agent/heartbeat")) return chain.proceed(request)
        val keyId = try {
            manager.get().keyIdForHeartbeat()
        } catch (e: Exception) {
            return chain.proceed(request)
        }
        return chain.proceed(request.newBuilder().header(HEADER_NAME, keyId).build())
    }

    companion object {
        const val HEADER_NAME = "X-Openmdm-Unlock-Key-Id"
    }
}
