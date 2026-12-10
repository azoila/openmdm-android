package com.openmdm.agent.ui.launcher.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.openmdm.agent.core.R
import com.openmdm.agent.ui.launcher.model.LauncherAppInfo
import com.openmdm.agent.ui.launcher.model.KioskAppInstallStatus
import com.openmdm.agent.ui.theme.AgentColors

/**
 * Screen showing the kiosk app installation status.
 * Displays different UI based on the installation phase.
 */
@Composable
fun KioskAppStatusScreen(
    status: KioskAppInstallStatus,
    kioskApp: LauncherAppInfo?,
    onOpenKioskApp: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AgentColors.Background),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .padding(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = AgentColors.Surface
            ),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            AnimatedContent(
                targetState = status,
                transitionSpec = {
                    fadeIn(animationSpec = tween(300)) togetherWith
                            fadeOut(animationSpec = tween(300))
                },
                label = "KioskAppStatusAnimation"
            ) { currentStatus ->
                when (currentStatus) {
                    is KioskAppInstallStatus.Waiting -> WaitingContent()
                    is KioskAppInstallStatus.Downloading -> DownloadingContent(currentStatus)
                    is KioskAppInstallStatus.Installing -> InstallingContent(currentStatus)
                    is KioskAppInstallStatus.Installed -> InstalledContent(
                        kioskApp = kioskApp,
                        onOpenKioskApp = onOpenKioskApp
                    )
                    is KioskAppInstallStatus.Error -> ErrorContent(
                        error = currentStatus,
                        onRetry = onRetry
                    )
                }
            }
        }
    }
}

@Composable
private fun WaitingContent() {
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.5f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    StatusContent(
        icon = Icons.Default.Schedule,
        iconTint = AgentColors.Accent,
        title = stringResource(R.string.kiosk_app_waiting_title),
        subtitle = stringResource(R.string.kiosk_app_waiting_subtitle),
        description = stringResource(R.string.kiosk_app_waiting_description),
        hint = stringResource(R.string.kiosk_app_waiting_hint),
        modifier = Modifier.alpha(alpha.coerceIn(0.7f, 1f))
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(48.dp),
            color = AgentColors.Accent,
            trackColor = AgentColors.ProgressBackground,
            strokeWidth = 4.dp
        )
    }
}

@Composable
private fun DownloadingContent(status: KioskAppInstallStatus.Downloading) {
    val progressText = if (status.progress > 0) {
        stringResource(R.string.kiosk_app_downloading_progress, status.progress)
    } else {
        stringResource(R.string.kiosk_app_downloading_preparing)
    }

    StatusContent(
        icon = Icons.Default.CloudDownload,
        iconTint = AgentColors.Info,
        title = stringResource(R.string.kiosk_app_downloading_title),
        subtitle = progressText
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            LinearProgressIndicator(
                progress = { status.progress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp),
                color = AgentColors.Accent,
                trackColor = AgentColors.ProgressBackground,
                strokeCap = StrokeCap.Round
            )

            if (status.totalBytes > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = formatBytes(status.downloadedBytes) + " / " + formatBytes(status.totalBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = AgentColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun InstallingContent(status: KioskAppInstallStatus.Installing) {
    val progressText = if (status.progress > 0 && status.progress < 100) {
        stringResource(R.string.kiosk_app_installing_progress)
    } else {
        stringResource(R.string.kiosk_app_installing_finishing)
    }

    StatusContent(
        icon = Icons.Default.InstallMobile,
        iconTint = AgentColors.Warning,
        title = stringResource(R.string.kiosk_app_installing_title),
        subtitle = progressText
    ) {
        if (status.progress > 0) {
            LinearProgressIndicator(
                progress = { status.progress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp),
                color = AgentColors.Accent,
                trackColor = AgentColors.ProgressBackground,
                strokeCap = StrokeCap.Round
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.size(48.dp),
                color = AgentColors.Accent,
                trackColor = AgentColors.ProgressBackground,
                strokeWidth = 4.dp
            )
        }
    }
}

@Composable
private fun InstalledContent(
    kioskApp: LauncherAppInfo?,
    onOpenKioskApp: () -> Unit
) {
    StatusContent(
        icon = Icons.Default.CheckCircle,
        iconTint = AgentColors.Success,
        title = stringResource(R.string.kiosk_app_installed_title),
        description = stringResource(R.string.kiosk_app_installed_description)
    ) {
        Button(
            onClick = onOpenKioskApp,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = AgentColors.Accent,
                contentColor = AgentColors.PrimaryDark
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.kiosk_app_open_button),
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}

@Composable
private fun ErrorContent(
    error: KioskAppInstallStatus.Error,
    onRetry: () -> Unit
) {
    val errorMessage = if (error.isDownloadError) {
        stringResource(R.string.kiosk_app_error_download)
    } else {
        stringResource(R.string.kiosk_app_error_install)
    }

    StatusContent(
        icon = Icons.Default.Error,
        iconTint = AgentColors.Error,
        title = stringResource(R.string.kiosk_app_error_title),
        description = errorMessage,
        hint = error.message
    ) {
        OutlinedButton(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(
                text = stringResource(R.string.action_retry),
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}

@Composable
private fun StatusContent(
    icon: ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    title: String,
    subtitle: String? = null,
    description: String? = null,
    hint: String? = null,
    modifier: Modifier = Modifier,
    progressContent: @Composable () -> Unit = {}
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Icon
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = iconTint
        )

        // Title
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = AgentColors.OnSurface,
            textAlign = TextAlign.Center
        )

        // Subtitle
        subtitle?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.titleMedium,
                color = AgentColors.Accent,
                textAlign = TextAlign.Center
            )
        }

        // Description
        description?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = AgentColors.TextSecondary,
                textAlign = TextAlign.Center
            )
        }

        // Progress content
        progressContent()

        // Hint
        hint?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = AgentColors.TextTertiary,
                textAlign = TextAlign.Center
            )
        }
    }
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes >= 1_000_000_000 -> String.format("%.1f GB", bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.1f KB", bytes / 1_000.0)
        else -> "$bytes B"
    }
}
