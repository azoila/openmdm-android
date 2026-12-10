package com.openmdm.agent.ui.unlock

import com.openmdm.agent.OpenMdmAgent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openmdm.agent.kiosk.KioskApps
import com.openmdm.agent.data.MDMRepository
import com.openmdm.agent.service.MDMService
import com.openmdm.agent.unlock.LocalUnlockCode
import com.openmdm.agent.unlock.LocalUnlockManager
import com.openmdm.agent.unlock.LocalUnlockManager.SubmitResult
import com.openmdm.agent.unlock.UnlockAttemptLimiter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject

data class LocalUnlockUiState(
    val challenge: String = "",
    val deviceId: String? = null,
    val provisioned: Boolean = true,
    val input: String = "",
    val message: String? = null,
    val lockedUntilElapsed: Long = 0L,
    val diagnostics: List<Pair<String, String>> = emptyList(),
    val connectivity: String? = null,
    val testingConnectivity: Boolean = false,
)

@HiltViewModel
class LocalUnlockViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val manager: LocalUnlockManager,
    private val mdmRepository: MDMRepository,
    private val okHttpClient: OkHttpClient,
) : ViewModel() {

    private val _state = MutableStateFlow(LocalUnlockUiState())
    val state: StateFlow<LocalUnlockUiState> = _state.asStateFlow()
    val session: StateFlow<LocalUnlockManager.ActiveSession?> = manager.session

    init {
        _state.update {
            it.copy(
                challenge = LocalUnlockCode.formatChallenge(manager.currentChallenge()),
                provisioned = manager.isProvisioned(),
                lockedUntilElapsed = lockoutEnd(manager.remainingLockoutMs()),
            )
        }
        viewModelScope.launch {
            _state.update { it.copy(deviceId = mdmRepository.getEnrollmentState().deviceId) }
        }
        refreshDiagnostics()
    }

    fun onDigit(d: Char) {
        _state.update {
            if (it.input.length >= LocalUnlockCode.CODE_DIGITS) it
            else it.copy(input = it.input + d, message = null)
        }
    }

    fun onBackspace() {
        _state.update { it.copy(input = it.input.dropLast(1), message = null) }
    }

    fun submit() {
        val typed = _state.value.input
        when (val r = manager.submitCode(typed)) {
            SubmitResult.Unlocked -> {
                _state.update { it.copy(input = "", message = null) }
                refreshDiagnostics()
            }
            is SubmitResult.Wrong -> _state.update {
                it.copy(input = "", message = "Código incorreto. Restam ${r.attemptsLeft} tentativas.")
            }
            is SubmitResult.LockedOut -> _state.update {
                it.copy(
                    input = "",
                    message = "Muitas tentativas erradas.",
                    lockedUntilElapsed = lockoutEnd(r.remainingMs),
                )
            }
            SubmitResult.NotProvisioned -> _state.update {
                it.copy(
                    input = "",
                    provisioned = false,
                    message = "Esta tela ainda não recebeu a chave de desbloqueio do servidor.",
                )
            }
        }
    }

    fun lockNow() = manager.end(LocalUnlockManager.REASON_MANUAL)

    fun setAdb(enabled: Boolean) {
        manager.setAdbEnabled(enabled).onFailure { e ->
            _state.update { it.copy(message = "ADB: ${e.message}") }
        }
        refreshDiagnostics()
    }

    fun syncNow() {
        val intent = Intent(context, MDMService::class.java).setAction(MDMService.ACTION_SYNC_NOW)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
        else context.startService(intent)
        _state.update { it.copy(message = "Sincronização solicitada.") }
    }

    fun testConnectivity() {
        if (_state.value.testingConnectivity) return
        _state.update { it.copy(testingConnectivity = true, connectivity = null) }
        viewModelScope.launch {
            val serverUrl = mdmRepository.getEnrollmentState().serverUrl.trimEnd('/')
            val result = withContext(Dispatchers.IO) {
                val started = SystemClock.elapsedRealtime()
                try {
                    okHttpClient.newCall(Request.Builder().url("$serverUrl/health").get().build())
                        .execute()
                        .use { resp ->
                            "HTTP ${resp.code} em ${SystemClock.elapsedRealtime() - started} ms ($serverUrl)"
                        }
                } catch (e: Exception) {
                    "Falhou: ${e.javaClass.simpleName}: ${e.message ?: "sem detalhe"}"
                }
            }
            _state.update { it.copy(connectivity = result, testingConnectivity = false) }
        }
    }

    fun refreshDiagnostics() {
        viewModelScope.launch {
            val enrollment = mdmRepository.getEnrollmentState()
            val suspended = mdmRepository.isKioskSuspended()
            val lastSync = enrollment.lastSync?.let { ms ->
                val ago = (System.currentTimeMillis() - ms) / 60_000
                "$ago min atrás (relógio da tela)"
            } ?: "nunca"
            val items = listOf(
                "Tela (MDM)" to (enrollment.deviceId ?: "não inscrita"),
                "Servidor" to enrollment.serverUrl,
                "Agent" to "${OpenMdmAgent.versionName} (${OpenMdmAgent.versionCode})",
                "App" to kioskAppVersion(),
                "Último heartbeat" to lastSync,
                "Manutenção (servidor)" to if (suspended) "sim" else "não",
                "Rede" to network(),
                "ADB" to when (adbEnabled()) { true -> "ligado"; false -> "desligado"; null -> "?" },
                "Hora da tela" to java.util.Date().toString(),
                "Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) ${Build.MODEL}",
            )
            _state.update { it.copy(diagnostics = items) }
        }
    }

    private fun lockoutEnd(remainingMs: Long) =
        if (remainingMs > 0) SystemClock.elapsedRealtime() + remainingMs else 0L

    private fun kioskAppVersion(): String = try {
        val pkg = KioskApps.configured.installed(context.packageManager) ?: return "não instalado"
        "${context.packageManager.getPackageInfo(pkg, 0).versionName} ($pkg)"
    } catch (e: Exception) {
        "não instalado"
    }

    @Suppress("DEPRECATION")
    private fun network(): String = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val info = cm.activeNetworkInfo
        if (info == null) "sem rede" else "${info.typeName} ${info.subtypeName.orEmpty()} " +
            if (info.isConnected) "(conectada)" else "(${info.state})"
    } catch (e: Exception) {
        "?"
    }

    private fun adbEnabled(): Boolean? = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED) == 1
    } catch (e: Exception) {
        null
    }

    companion object {
        val MAX_FAILURES = UnlockAttemptLimiter.MAX_FAILURES
    }
}
