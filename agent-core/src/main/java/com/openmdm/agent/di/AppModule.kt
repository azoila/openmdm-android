package com.openmdm.agent.di

import com.openmdm.agent.OpenMdmAgent
import android.content.Context
import androidx.room.Room
import androidx.work.WorkManager
import com.openmdm.agent.data.ProvisioningStore
import com.openmdm.agent.di.ServerUrl
import com.openmdm.agent.data.MDMApi
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.data.local.MDMDatabase
import com.openmdm.agent.data.local.dao.CommandDao
import com.openmdm.agent.data.repository.AppRepositoryImpl
import com.openmdm.agent.domain.repository.IAppRepository
import com.openmdm.agent.domain.repository.IEnrollmentRepository
import com.openmdm.agent.network.LocalUnlockHeaderInterceptor
import com.openmdm.agent.network.PinningAwareCallFactory
import com.openmdm.agent.network.PinningOverride
import com.openmdm.library.network.ProtocolHeaderInterceptor
import com.openmdm.agent.network.RetryInterceptor
import com.openmdm.agent.network.AgentCertificatePinner
import com.openmdm.library.security.AndroidKeystoreDeviceIdentity
import com.openmdm.library.security.DeviceIdentity
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    /**
     * The protocol-v2 header interceptor lives in `:library` and is deliberately
     * un-annotated there — a published AAR should not carry javax.inject
     * annotations for consumers who do not use Hilt. So the agent binds it here.
     */
    @Provides
    @Singleton
    fun provideProtocolHeaderInterceptor(): ProtocolHeaderInterceptor =
        ProtocolHeaderInterceptor()

    @Provides
    @Singleton
    fun provideOkHttpClient(
        protocolHeaderInterceptor: ProtocolHeaderInterceptor,
        retryInterceptor: RetryInterceptor,
        localUnlockHeaderInterceptor: LocalUnlockHeaderInterceptor,
    ): OkHttpClient {
        return OkHttpClient.Builder()
            // Protocol header must be stamped FIRST so the retry
            // interceptor's synthetic requests carry it too. The agent
            // reads the v2 AgentEnvelope bodies through typed Retrofit
            // models (MDMApi), so AgentEnvelopeInterceptor is NOT installed.
            .addInterceptor(protocolHeaderInterceptor)
            // Heartbeats carry the on-site unlock key id.
            .addInterceptor(localUnlockHeaderInterceptor)
            .addInterceptor(retryInterceptor)
            .apply {
                // TLS certificate pinning, configured at build time (see
                // AgentCertificatePinner and the release guard in
                // agent/build.gradle.kts). Without it, pinned-key enrollment
                // is a net regression: a MITM on first-enroll can capture
                // the device's public key.
                AgentCertificatePinner.fromConfig()?.let { pinner ->
                    certificatePinner(pinner)
                }
            }
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .apply {
                if (OpenMdmAgent.config.httpLogging) {
                    // The fleet runs the debug-signed build and collect_agent_logs
                    // uploads logcat, so never log headers or bodies here: they
                    // carry the device's bearer token.
                    addInterceptor(HttpLoggingInterceptor().apply {
                        level = HttpLoggingInterceptor.Level.BASIC
                    })
                }
            }
            .build()
    }

    @Provides
    @Singleton
    fun provideDeviceIdentity(
        @ApplicationContext context: Context,
    ): DeviceIdentity = AndroidKeystoreDeviceIdentity(context)

    @Provides
    @Singleton
    fun providePinningOverride(@ApplicationContext context: Context): PinningOverride =
        PinningOverride(
            context.getSharedPreferences("pinning_override", Context.MODE_PRIVATE),
            OpenMdmAgent.config.pinOverridePublicKey,
        )

    @Provides
    @Singleton
    fun provideProvisioningStore(
        @ApplicationContext context: Context,
    ): ProvisioningStore = ProvisioningStore(context)

    /**
     * The server this device actually talks to.
     *
     * A device provisioned by QR / NFC / `afw#` / zero-touch is told its server in
     * the admin extras bundle, and that is the **only** channel through which it
     * learns it. `AgentConfig.serverUrl` is a build-time default — right for
     * a fleet that forks and rebuilds the agent, useless for one that provisions a
     * stock APK against its own server.
     *
     * So provisioning wins, and the build-time value is the fallback. This is the
     * one place that decision needs to be made: everything downstream (Retrofit,
     * the enrollment use case) reads through here.
     */
    @Provides
    @Singleton
    @ServerUrl
    fun provideServerUrl(@ApplicationContext context: Context): String {
        val provisioned = ProvisioningStore(context).serverUrl
        val effective = provisioned ?: OpenMdmAgent.config.serverUrl
        return if (effective.endsWith("/")) effective else "$effective/"
    }

    @Provides
    @Singleton
    fun provideRetrofit(
        okHttpClient: OkHttpClient,
        @ServerUrl serverUrl: String,
        pinningOverride: PinningOverride,
    ): Retrofit {
        return Retrofit.Builder()
            .baseUrl(serverUrl)
            // Pinned client normally; same client without pins while a
            // signed FCM override is active (see PinningOverride).
            .callFactory(PinningAwareCallFactory(okHttpClient, pinningOverride))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    @Provides
    @Singleton
    fun provideMDMApi(retrofit: Retrofit): MDMApi {
        return retrofit.create(MDMApi::class.java)
    }

    @Provides
    @Singleton
    fun provideMDMRepository(@ApplicationContext context: Context): MDMRepository {
        return MDMRepository(context)
    }

    // ============================================
    // Room Database
    // ============================================

    @Provides
    @Singleton
    fun provideMDMDatabase(@ApplicationContext context: Context): MDMDatabase {
        return Room.databaseBuilder(
            context,
            MDMDatabase::class.java,
            MDMDatabase.DATABASE_NAME
        ).build()
    }

    @Provides
    @Singleton
    fun provideCommandDao(database: MDMDatabase): CommandDao {
        return database.commandDao()
    }

    // ============================================
    // WorkManager
    // ============================================

    @Provides
    @Singleton
    fun provideWorkManager(@ApplicationContext context: Context): WorkManager {
        return WorkManager.getInstance(context)
    }
}

/**
 * Module for binding interfaces to implementations.
 *
 * Uses @Binds for efficient interface-to-implementation binding.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindEnrollmentRepository(impl: MDMRepository): IEnrollmentRepository

    @Binds
    @Singleton
    abstract fun bindAppRepository(impl: AppRepositoryImpl): IAppRepository
}
