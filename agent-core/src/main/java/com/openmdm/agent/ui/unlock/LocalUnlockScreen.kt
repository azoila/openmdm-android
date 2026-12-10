package com.openmdm.agent.ui.unlock

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openmdm.agent.ui.theme.AgentColors
import com.openmdm.agent.unlock.LocalUnlockCode
import com.openmdm.agent.unlock.LocalUnlockManager
import kotlinx.coroutines.delay

/** Elapsed clock that ticks once a second, for countdowns. */
@Composable
private fun rememberElapsedNow(): Long {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = SystemClock.elapsedRealtime()
        }
    }
    return now
}

private fun mmss(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun LocalUnlockLockedContent(
    state: LocalUnlockUiState,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
) {
    val now = rememberElapsedNow()
    val lockedFor = (state.lockedUntilElapsed - now).coerceAtLeast(0)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(AgentColors.Background)
            .padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Desbloqueio técnico", style = MaterialTheme.typography.headlineSmall, color = Color.White)
            Text(
                "Informe este desafio a quem tem acesso ao portal (Dispositivo → Gerenciamento → " +
                    "Código de Desbloqueio) e digite o código recebido.",
                color = AgentColors.TextSecondary,
            )
            Text("Desafio", color = AgentColors.TextSecondary, fontSize = 14.sp)
            Text(
                state.challenge,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 44.sp,
                color = AgentColors.Accent,
            )
            state.deviceId?.let {
                Text("Tela: $it", color = AgentColors.TextSecondary, fontSize = 12.sp)
            }
            if (!state.provisioned) {
                Text(
                    "Esta tela ainda não recebeu a chave de desbloqueio (precisa de um heartbeat " +
                        "com o agent 1.17 ou mais novo). Nenhum código vai funcionar.",
                    color = AgentColors.Error,
                )
            }
            if (lockedFor > 0) {
                Text("Aguarde ${mmss(lockedFor)} para tentar de novo.", color = AgentColors.Error)
            }
            state.message?.let { Text(it, color = AgentColors.Error) }
            OutlinedButton(onClick = onCancel) { Text("Cancelar") }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val typed = state.input.padEnd(LocalUnlockCode.CODE_DIGITS, '•')
            Text(
                typed.substring(0, 4) + " " + typed.substring(4),
                fontFamily = FontFamily.Monospace,
                fontSize = 32.sp,
                color = Color.White,
            )
            Spacer(Modifier.height(12.dp))
            val enabled = lockedFor == 0L
            listOf("123", "456", "789").forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { d -> KeypadButton(d.toString(), enabled) { onDigit(d) } }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KeypadButton("⌫", enabled, onBackspace)
                KeypadButton("0", enabled) { onDigit('0') }
                KeypadButton(
                    "OK",
                    enabled && state.input.length == LocalUnlockCode.CODE_DIGITS,
                    onSubmit,
                )
            }
        }
    }
}

@Composable
private fun KeypadButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = 84.dp, height = 60.dp),
        colors = ButtonDefaults.buttonColors(containerColor = AgentColors.Primary),
    ) { Text(label, fontSize = 22.sp) }
}

@Composable
fun LocalUnlockSessionContent(
    state: LocalUnlockUiState,
    session: LocalUnlockManager.ActiveSession,
    onTestConnectivity: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenKioskApp: () -> Unit,
    onSetAdb: (Boolean) -> Unit,
    onLockNow: () -> Unit,
    onClose: () -> Unit,
) {
    val now = rememberElapsedNow()
    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(AgentColors.Background)
            .padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Tela desbloqueada", style = MaterialTheme.typography.headlineSmall, color = Color.White)
            Text(
                "Volta ao kiosk em ${mmss(session.endsAtElapsed - now)} ou ao reiniciar.",
                color = AgentColors.Accent,
            )
            Spacer(Modifier.height(8.dp))
            state.diagnostics.forEach { (label, value) ->
                Row {
                    Text(label, color = AgentColors.TextSecondary, modifier = Modifier.width(180.dp))
                    Text(value, color = Color.White)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            state.connectivity?.let { Text("Conexão: $it", color = Color.White) }
            state.message?.let { Text(it, color = AgentColors.TextSecondary) }
        }

        Column(
            modifier = Modifier.width(260.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ActionButton(if (state.testingConnectivity) "Testando…" else "Testar conexão", onTestConnectivity)
            ActionButton("Sincronizar agora", onSyncNow)
            ActionButton("Abrir configurações", onOpenSettings)
            ActionButton("Abrir app", onOpenKioskApp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Depuração USB (ADB)", color = Color.White, modifier = Modifier.weight(1f))
                Switch(checked = session.adbEnabled, onCheckedChange = onSetAdb)
            }
            Button(
                onClick = onLockNow,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = AgentColors.Accent),
            ) { Text("Bloquear agora") }
            OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                Text("Fechar (continua desbloqueada)")
            }
        }
    }
}

@Composable
private fun ActionButton(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(label) }
}
