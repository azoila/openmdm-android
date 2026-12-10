package com.openmdm.agent.ui.unlock

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.openmdm.agent.kiosk.KioskApps
import com.openmdm.agent.ui.theme.OpenMDMAgentTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay

/**
 * On-site unlock screen (agent 1.17+). Opened by 7 taps in the top-left
 * corner of the launcher or the kiosk app (which starts it through
 * [ACTION_LOCAL_UNLOCK]). Exported on purpose: the code is the gate, not the
 * caller. Runs in its own task, so closing it returns to whatever was on top
 * (the kiosk app) instead of the launcher, which would read that as a crash.
 */
@AndroidEntryPoint
class LocalUnlockActivity : ComponentActivity() {

    private val viewModel: LocalUnlockViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OpenMDMAgentTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
                val session by viewModel.session.collectAsStateWithLifecycle()
                val current = session
                if (current == null) {
                    // Nobody typing: give the screen back to the kiosk app.
                    LaunchedEffect(state.input, state.message) {
                        delay(IDLE_CLOSE_MS)
                        finish()
                    }
                    LocalUnlockLockedContent(
                        state = state,
                        onDigit = viewModel::onDigit,
                        onBackspace = viewModel::onBackspace,
                        onSubmit = viewModel::submit,
                        onCancel = ::finish,
                    )
                } else {
                    LaunchedEffect(current) { viewModel.refreshDiagnostics() }
                    LocalUnlockSessionContent(
                        state = state,
                        session = current,
                        onTestConnectivity = viewModel::testConnectivity,
                        onSyncNow = viewModel::syncNow,
                        onOpenSettings = { open(Intent(Settings.ACTION_SETTINGS)) },
                        onOpenKioskApp = {
                            KioskApps.configured.installed(packageManager)
                                ?.let(packageManager::getLaunchIntentForPackage)
                                ?.let(::open)
                                ?: Toast.makeText(this, "App não instalado", Toast.LENGTH_SHORT).show()
                        },
                        onSetAdb = viewModel::setAdb,
                        onLockNow = {
                            viewModel.lockNow()
                            finish()
                        },
                        onClose = ::finish,
                    )
                }
            }
        }
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val ACTION_LOCAL_UNLOCK = "com.openmdm.agent.action.LOCAL_UNLOCK"
        private const val IDLE_CLOSE_MS = 2 * 60_000L

        fun start(context: Context) {
            context.startActivity(
                Intent(context, LocalUnlockActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
