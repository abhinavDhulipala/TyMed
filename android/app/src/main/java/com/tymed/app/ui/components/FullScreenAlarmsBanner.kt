package com.tymed.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tymed.app.ui.theme.TymedColors
import com.tymed.app.ui.theme.TymedRadii
import com.tymed.app.ui.theme.TymedSpacing

/** Shown while Android won't let TyMed's alarms take over the screen (see
 * [com.tymed.app.alarm.canShowFullScreenAlarms]). Not dismissible: it goes away once the setting
 * is turned on, since without it a dose alarm is easy to miss. */
@Composable
fun FullScreenAlarmsBanner(onTurnOn: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(TymedColors.warningMuted, RoundedCornerShape(TymedRadii.md))
            .border(1.dp, TymedColors.warning, RoundedCornerShape(TymedRadii.md))
            .padding(TymedSpacing.md),
        verticalArrangement = Arrangement.spacedBy(TymedSpacing.sm),
    ) {
        Text(text = "Alarms can't take over your screen", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TymedColors.text)
        Text(
            text = "Full-screen notifications are turned off for TyMed, so when a dose is due your phone " +
                "only shows a notification instead of the alarm screen. That's easy to miss.",
            fontSize = 14.sp,
            color = TymedColors.text,
        )
        Button(
            onClick = onTurnOn,
            colors = ButtonDefaults.buttonColors(containerColor = TymedColors.primary),
        ) { Text("Turn on") }
    }
}
