package com.openmdm.agent.ui.unlock

import android.os.SystemClock
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.openmdm.agent.unlock.TapSequenceDetector

/** Invisible corner that opens the on-site unlock after 7 quick taps. */
@Composable
fun LocalUnlockHotspot(onTriggered: () -> Unit, modifier: Modifier = Modifier) {
    val detector = remember { TapSequenceDetector() }
    val latest = rememberUpdatedState(onTriggered)
    Box(
        modifier = modifier
            .size(HOTSPOT_SIZE)
            .pointerInput(Unit) {
                detectTapGestures {
                    if (detector.onTap(SystemClock.uptimeMillis())) latest.value()
                }
            }
    )
}

val HOTSPOT_SIZE = 120.dp
