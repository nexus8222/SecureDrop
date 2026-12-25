package com.securedrop.lan.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.lan.security.AppLockManager
import com.securedrop.lan.ui.theme.*

@Composable
fun AppLockScreen(
    lockManager: AppLockManager,
    isTv: Boolean,
    onRequestBiometric: () -> Unit,
    onUnlocked: () -> Unit,
) {
    var entered by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun pushDigit(d: String) {
        if (entered.length >= 6) return
        entered += d
        error = null
    }

    fun submit() {
        if (lockManager.verifyPin(entered)) {
            onUnlocked()
        } else {
            error = "Incorrect PIN"
            entered = ""
        }
    }

    Box(
        modifier = Modifier.fillMaxSize().background(SdColors.Bg).padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        SdCard(
            modifier = Modifier.widthIn(max = 390.dp),
            hero = true,
            accentBorder = SdColors.Emerald.copy(alpha = 0.6f),
            padding = 24.dp,
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .align(Alignment.CenterHorizontally)
                    .clip(CircleShape)
                    .background(SdColors.Emerald.copy(alpha = 0.16f))
                    .border(1.dp, SdColors.Emerald.copy(alpha = 0.5f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(SdIcons.Lock, contentDescription = null, tint = SdColors.EmeraldGlow, modifier = Modifier.size(26.dp))
            }
            Text("SecureDrop Vault", style = MaterialTheme.typography.titleLarge, modifier = Modifier.align(Alignment.CenterHorizontally))
            Text(
                if (isTv) "Enter PIN with TV Remote D-Pad" else "Enter PIN or unlock with Biometrics",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Text(
                text = if (entered.isEmpty()) "•  •  •  •" else "●  ".repeat(entered.length).trim(),
                fontSize = 26.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.ExtraBold,
                color = SdColors.EmeraldGlow,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp),
            )
            error?.let {
                Text(it, color = SdColors.Rose, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.CenterHorizontally))
            }

            listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("⌫", "0", "OK"),
            ).forEach { row ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { key ->
                        SdButton(
                            text = key,
                            onClick = {
                                when (key) {
                                    "⌫" -> if (entered.isNotEmpty()) entered = entered.dropLast(1)
                                    "OK" -> submit()
                                    else -> pushDigit(key)
                                }
                            },
                            outlined = key != "OK",
                            containerColor = if (key == "OK") SdColors.Emerald else if (key == "⌫") SdColors.Rose else SdColors.TextSecondary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            if (!isTv) {
                SdButton("Unlock with Fingerprint / Face", onClick = onRequestBiometric, icon = SdIcons.ShieldBolt, outlined = true, containerColor = SdColors.Cyan, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
