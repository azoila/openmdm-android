package com.openmdm.agent.di

import android.content.Context
import androidx.room.Room
import androidx.work.WorkManager
import com.openmdm.agent.BuildConfig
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
import com.openmdm.agent.network.ProtocolHeaderInterceptor
import com.openmdm.agent.network.RetryInterceptor
import com.openmdm.agent.network.ServerCertificatePinner
import com.openmdm.agent.security.AndroidKeystoreDeviceIdentity
import com.openmdm.agent.security.DeviceIdentity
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

    @Provides
    @Singleton
    fun provideOkHttpClient(
        retryInterceptor: RetryInterceptor,
        protocolHeaderInterceptor: ProtocolHeaderInterceptor,
        localUnlockHeaderInterceptor: LocalUnlockHeaderInterceptor,
    ): OkHttpClient {
        return OkHttpClient.Builder()
            // Stamp every request with X-Openmdm-Protocol: 2 so the
            // server returns AgentEnvelope bodies.
            .addInterceptor(protocolHeaderInterceptor)
            // Heartbeats carry the on-site unlock key id (agent 1.17+).
            .addInterceptor(localUnlockHeaderInterceptor)
            .addInterceptor(retryInterceptor)
            .apply {
                // TLS certificate pinning is opt-in via BuildConfig.
                // Without a pin configured at build time, pinned-key
                // enrollment (Phase 2b) is a net security regression
                // because a MITM on first-enroll can substitute the
                // attacker's server TLS cert and capture the device's
                // public key. See ServerCertificatePinner KDoc for
                // the gradle property wiring and how to obtain the
                // SPKI hash. Pinning stays disabled until the
                // production pin values are supplied — at which
                // point this code picks them up automatically.
                ServerCertificatePinner.fromBuildConfig()?.let { pinner ->
                    certificatePinner(pinner)
                }
            }
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .apply {
                if (BuildConfig.DEBUG) {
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
            BuildConfig.PIN_OVERRIDE_PUBLIC_KEY,
        )

    @Provides
    @Singleton
    fun provideRetrofit(okHttpClient: OkHttpClient, pinningOverride: PinningOverride): Retrofit {
        return Retrofit.Builder()
            .baseUrl(BuildConfig.MDM_SERVER_URL.let {
                if (it.endsWith("/")) it else "$it/"
            })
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
