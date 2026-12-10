package com.openmdm.agent.ui.launcher.components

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhonelinkSetup
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.openmdm.agent.R
import com.openmdm.agent.ui.theme.AgentColors
import com.openmdm.agent.ui.theme.OpenMDMAgentTheme

/**
 * Enrollment screen shown when the device is not yet enrolled.
 * Requires user to enter a device code to complete enrollment.
 * Uses the agent theme colors.
 */
@Composable
fun EnrollmentScreen(
    errorMessage: String?,
    isEnrolling: Boolean,
    onEnroll: (deviceCode: String) -> Unit,
    onScanQrCode: () -> Unit = {},
    isDeviceOwner: Boolean = true,
    modifier: Modifier = Modifier
) {
    var deviceCode by remember { mutableStateOf("") }

    // Format raw code to API format (XXXX-XXXX)
    fun formattedCode(): String =
        if (deviceCode.length > 4) "${deviceCode.substring(0, 4)}-${deviceCode.substring(4)}"
        else deviceCode

    // Visual transformation to display hyphen (XXXX-XXXX) without modifying the actual value
    val deviceCodeTransformation = remember {
        VisualTransformation { text ->
            val raw = text.text
            val formatted = if (raw.length > 4) {
                "${raw.substring(0, 4)}-${raw.substring(4)}"
            } else {
                raw
            }
            TransformedText(
                AnnotatedString(formatted),
                object : OffsetMapping {
                    override fun originalToTransformed(offset: Int): Int =
                        if (offset <= 4) offset else offset + 1
                    override fun transformedToOriginal(offset: Int): Int =
                        if (offset <= 4) offset else (offset - 1).coerceAtMost(raw.length)
                }
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AgentColors.Background),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 400.dp),
            colors = CardDefaults.cardColors(
                containerColor = AgentColors.Surface
            ),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Logo/Icon with accent color
                Icon(
                    imageVector = Icons.Default.PhonelinkSetup,
                    contentDescription = null,
                    modifier = Modifier.size(72.dp),
                    tint = AgentColors.Accent
                )

                // App name / Title
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    color = AgentColors.OnSurface,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = stringResource(R.string.enrollment_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = AgentColors.PrimaryLight
                )

                Text(
                    text = stringResource(R.string.enrollment_enter_code_description),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = AgentColors.TextSecondary
                )

                // Device Owner warning
                if (!isDeviceOwner) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = AgentColors.Error.copy(alpha = 0.15f)
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = AgentColors.Warning,
                                modifier = Modifier.size(24.dp)
                            )
                            Text(
                                text = stringResource(R.string.enrollment_device_owner_required),
                                style = MaterialTheme.typography.titleSmall,
                                color = AgentColors.Warning,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(R.string.enrollment_device_owner_description),
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                                color = AgentColors.TextSecondary
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Device Code field
                OutlinedTextField(
                    value = deviceCode,
                    onValueChange = { input ->
                        deviceCode = input.uppercase().filter { it.isLetterOrDigit() }.take(8)
                    },
                    visualTransformation = deviceCodeTransformation,
                    label = { Text(stringResource(R.string.enrollment_device_code)) },
                    placeholder = { Text(stringResource(R.string.enrollment_device_code_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !isEnrolling && isDeviceOwner,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = AgentColors.OnSurface,
                        unfocusedTextColor = AgentColors.OnSurface,
                        focusedBorderColor = AgentColors.Accent,
                        unfocusedBorderColor = AgentColors.Outline,
                        focusedLabelColor = AgentColors.Accent,
                        unfocusedLabelColor = AgentColors.TextSecondary,
                        cursorColor = AgentColors.Accent,
                        disabledTextColor = AgentColors.TextDisabled,
                        disabledBorderColor = AgentColors.OutlineVariant,
                        disabledLabelColor = AgentColors.TextDisabled
                    ),
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (deviceCode.length == 8 && !isEnrolling && isDeviceOwner) {
                                onEnroll(formattedCode())
                            }
                        }
                    )
                )

                // Error message
                if (errorMessage != null) {
                    Text(
                        text = errorMessage,
                        color = AgentColors.Error,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Enroll button with the accent color
                Button(
                    onClick = { onEnroll(formattedCode()) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    enabled = deviceCode.length == 8 && !isEnrolling && isDeviceOwner,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AgentColors.Accent,
                        contentColor = AgentColors.PrimaryDark,
                        disabledContainerColor = AgentColors.Accent.copy(alpha = 0.3f),
                        disabledContentColor = AgentColors.PrimaryDark.copy(alpha = 0.5f)
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (isEnrolling) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = AgentColors.PrimaryDark
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                    }
                    Text(
                        text = stringResource(
                            if (isEnrolling) R.string.enrollment_button_enrolling
                            else R.string.enrollment_button
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // QR Code scan option
                TextButton(
                    onClick = onScanQrCode,
                    enabled = !isEnrolling
                ) {
                    Icon(
                        imageVector = Icons.Default.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = AgentColors.PrimaryLight
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.enrollment_scan_qr),
                        color = AgentColors.PrimaryLight
                    )
                }
            }
        }
    }
}

/**
 * Loading screen shown while checking enrollment status or fetching policy.
 * Uses the agent theme.
 */
@Composable
fun LoadingScreen(
    message: String? = null,
    modifier: Modifier = Modifier
) {
    val displayMessage = message ?: stringResource(R.string.launcher_loading)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AgentColors.Background),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(56.dp),
                color = AgentColors.Accent,
                trackColor = AgentColors.ProgressBackground,
                strokeWidth = 4.dp
            )
            Text(
                text = displayMessage,
                style = MaterialTheme.typography.bodyLarge,
                color = AgentColors.OnBackground
            )
        }
    }
}

// ============================================
// Preview Functions
// ============================================

@Preview(showBackground = true, name = "Enrollment Screen - Default")
@Composable
private fun EnrollmentScreenPreview() {
    OpenMDMAgentTheme {
        EnrollmentScreen(
            errorMessage = null,
            isEnrolling = false,
            onEnroll = { _ -> },
            onScanQrCode = {}
        )
    }
}

@Preview(showBackground = true, name = "Enrollment Screen - Error")
@Composable
private fun EnrollmentScreenErrorPreview() {
    OpenMDMAgentTheme {
        EnrollmentScreen(
            errorMessage = "Código inválido. Verifique e tente novamente.",
            isEnrolling = false,
            onEnroll = { _ -> },
            onScanQrCode = {}
        )
    }
}

@Preview(showBackground = true, name = "Enrollment Screen - Loading")
@Composable
private fun EnrollmentScreenLoadingPreview() {
    OpenMDMAgentTheme {
        EnrollmentScreen(
            errorMessage = null,
            isEnrolling = true,
            onEnroll = { _ -> },
            onScanQrCode = {}
        )
    }
}

@Preview(showBackground = true, name = "Loading Screen")
@Composable
private fun LoadingScreenPreview() {
    OpenMDMAgentTheme {
        LoadingScreen()
    }
}
