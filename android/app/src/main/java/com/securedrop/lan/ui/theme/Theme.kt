package com.securedrop.lan.ui.theme

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Flagship Obsidian-Emerald Design System for SecureDrop Mobile & Android TV.
 * Deep layered elevation, hairline specular borders, restrained high-contrast accents,
 * and buttery animated TV D-Pad focus scaling.
 */
object SdColors {
    val Bg = Color(0xFF060911)
    val BgElevated = Color(0xFF0B1120)
    val Surface = Color(0xFF0F172A)
    val SurfaceAlt = Color(0xFF162036)
    val SurfaceGlass = Color(0xFF19253D)
    val Border = Color(0xFF1E2C45)
    val BorderHairline = Color(0xFF2B3D5E)
    val Emerald = Color(0xFF10B981)
    val EmeraldDark = Color(0xFF059669)
    val EmeraldGlow = Color(0xFF34D399)
    val Amber = Color(0xFFF59E0B)
    val Cyan = Color(0xFF38BDF8)
    val Violet = Color(0xFFA78BFA)
    val Rose = Color(0xFFF43F5E)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFFCBD5E1)
    val TextMuted = Color(0xFF7E91B0)

    val CardGradient = Brush.verticalGradient(listOf(Color(0xFF131D32), Color(0xFF0D1526)))
    val HeroGradient = Brush.linearGradient(listOf(Color(0xFF0E2924), Color(0xFF0D192E), Color(0xFF111827)))
    val PrimaryButtonGradient = Brush.horizontalGradient(listOf(Color(0xFF10B981), Color(0xFF0EA5E9)))
}

private val DarkColorScheme = darkColorScheme(
    primary = SdColors.Emerald,
    onPrimary = Color(0xFF03140E),
    secondary = SdColors.Cyan,
    onSecondary = Color(0xFF04131D),
    tertiary = SdColors.Amber,
    background = SdColors.Bg,
    onBackground = SdColors.TextPrimary,
    surface = SdColors.Surface,
    onSurface = SdColors.TextPrimary,
    surfaceVariant = SdColors.SurfaceAlt,
    onSurfaceVariant = SdColors.TextMuted,
    error = SdColors.Rose,
    outline = SdColors.Border,
)

@Composable
fun SecureDropTheme(isTv: Boolean, content: @Composable () -> Unit) {
    val scale = if (isTv) 1.08f else 1.0f
    val typography = Typography(
        titleLarge = MaterialTheme.typography.titleLarge.copy(
            fontSize = (20 * scale).sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.3).sp,
            color = SdColors.TextPrimary,
        ),
        titleMedium = MaterialTheme.typography.titleMedium.copy(
            fontSize = (15.5f * scale).sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.1).sp,
            color = SdColors.TextPrimary,
        ),
        bodyMedium = MaterialTheme.typography.bodyMedium.copy(
            fontSize = (13.5f * scale).sp,
            color = SdColors.TextSecondary,
        ),
        bodySmall = MaterialTheme.typography.bodySmall.copy(
            fontSize = (11.5f * scale).sp,
            color = SdColors.TextMuted,
        ),
        labelMedium = MaterialTheme.typography.labelMedium.copy(
            fontSize = (11.5f * scale).sp,
            fontWeight = FontWeight.SemiBold,
            color = SdColors.TextSecondary,
        ),
    )
    MaterialTheme(colorScheme = DarkColorScheme, typography = typography) {
        CompositionLocalProvider(LocalContentColor provides SdColors.TextPrimary) {
            content()
        }
    }
}

/**
 * Flagship Layered Card with subtle vertical gradient, top specular hairline,
 * and smooth animated Apple TV-style D-Pad focus elevation & halo.
 */
@Composable
fun SdCard(
    modifier: Modifier = Modifier,
    accentBorder: Color = SdColors.Border,
    hero: Boolean = false,
    onClick: (() -> Unit)? = null,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.015f else 1f, tween(130), label = "cardScale")
    val shape = RoundedCornerShape(16.dp)
    val borderColor = if (focused) SdColors.EmeraldGlow else accentBorder
    val borderWidth = if (focused) 2.2.dp else 1.dp

    val bgBrush = when {
        focused -> Brush.verticalGradient(listOf(Color(0xFF1A2A44), Color(0xFF121E33)))
        hero -> SdColors.HeroGradient
        else -> SdColors.CardGradient
    }

    val mod = modifier
        .fillMaxWidth()
        .scale(scale)
        .clip(shape)
        .background(bgBrush, shape)
        .border(borderWidth, borderColor, shape)
        .let { m ->
            if (onClick != null) {
                m.onFocusChanged { focused = it.isFocused }
                    .focusable()
                    .clickable(onClick = onClick)
            } else m
        }
        .padding(padding)

    Column(modifier = mod, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CompositionLocalProvider(LocalContentColor provides SdColors.TextPrimary) {
            content()
        }
    }
}

/**
 * Production Button with optional leading vector icon, cohesive glass secondary style,
 * and luminous D-Pad focus ring + micro-scale feedback.
 */
@Composable
fun SdButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    containerColor: Color = SdColors.Emerald,
    contentColor: Color = Color(0xFF03140E),
    outlined: Boolean = false,
    enabled: Boolean = true,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.04f else 1f, tween(110), label = "btnScale")
    val shape = RoundedCornerShape(11.dp)

    if (outlined) {
        val fg = if (focused) Color.White else if (containerColor == SdColors.TextMuted) SdColors.TextSecondary else containerColor
        val bg = if (focused) containerColor.copy(alpha = 0.28f) else Color(0xFF141E32)
        val brd = if (focused) BorderStroke(2.2.dp, Color.White) else BorderStroke(1.dp, containerColor.copy(alpha = 0.40f))
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            shape = shape,
            border = brd,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = fg, containerColor = bg),
            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 9.dp),
            modifier = modifier.scale(scale).onFocusChanged { focused = it.isFocused },
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        val bg = if (focused) SdColors.EmeraldGlow else containerColor
        val brd = if (focused) BorderStroke(2.2.dp, Color.White) else null
        Button(
            onClick = onClick,
            enabled = enabled,
            shape = shape,
            border = brd,
            colors = ButtonDefaults.buttonColors(containerColor = bg, contentColor = contentColor),
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 10.dp),
            modifier = modifier.scale(scale).onFocusChanged { focused = it.isFocused },
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Clean Segmented Pill Control (Linear / Apple style) replacing cluttered rows of colored buttons.
 */
@Composable
fun SdSegmentedBar(
    options: List<Pair<String, String>>, // id -> label
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0A101E))
            .border(1.dp, SdColors.Border, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (id, label) ->
            val selected = id == selectedId
            var focused by remember { mutableStateOf(false) }
            val shape = RoundedCornerShape(9.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(
                        when {
                            selected -> SdColors.Emerald
                            focused -> SdColors.SurfaceGlass
                            else -> Color.Transparent
                        }
                    )
                    .border(
                        width = if (focused) 2.dp else 0.dp,
                        color = if (focused) Color.White else Color.Transparent,
                        shape = shape,
                    )
                    .onFocusChanged { focused = it.isFocused }
                    .focusable()
                    .clickable { onSelect(id) }
                    .padding(vertical = 9.dp, horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (selected) Color(0xFF03140E) else if (focused) Color.White else SdColors.TextSecondary,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun SdTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        singleLine = singleLine,
        minLines = minLines,
        visualTransformation = visualTransformation,
        shape = RoundedCornerShape(11.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = SdColors.EmeraldGlow,
            unfocusedBorderColor = SdColors.BorderHairline,
            focusedContainerColor = Color(0xFF090F1C),
            unfocusedContainerColor = Color(0xFF090F1C),
            focusedTextColor = SdColors.TextPrimary,
            unfocusedTextColor = SdColors.TextPrimary,
            focusedLabelColor = SdColors.EmeraldGlow,
            unfocusedLabelColor = SdColors.TextMuted,
            cursorColor = SdColors.EmeraldGlow,
        ),
        modifier = modifier,
    )
}

@Composable
fun SdPill(text: String, color: Color = SdColors.Emerald) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.38f)),
    ) {
        Text(
            text = text,
            color = color,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun SdSectionHeader(title: String, subtitle: String? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = SdColors.TextPrimary)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall)
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun SdStatTile(
    label: String,
    value: String,
    icon: ImageVector,
    accent: Color = SdColors.Emerald,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(13.dp))
            .background(Color(0xFF0B1221))
            .border(1.dp, SdColors.Border, RoundedCornerShape(13.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
            Text(label.uppercase(), fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = SdColors.TextMuted, letterSpacing = 0.6.sp)
        }
        Text(value, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 13.5.sp, color = SdColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun LiveStatusDot(active: Boolean, color: Color = SdColors.EmeraldGlow) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = if (active) 0.35f else 0.7f,
        targetValue = if (active) 1f else 0.7f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "dotAlpha",
    )
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
    )
}

@Composable
fun FileTypeBadge(filename: String) {
    val ext = filename.substringAfterLast('.', "").uppercase().take(4).ifBlank { "FILE" }
    val color = when (ext) {
        "MP4", "MKV", "MOV", "WEBM" -> SdColors.Amber
        "APK" -> SdColors.Emerald
        "ZIP", "TAR", "GZ", "7Z" -> SdColors.Violet
        "JPG", "JPEG", "PNG", "WEBP" -> SdColors.Cyan
        "PDF", "TXT", "MD", "JSON", "LOG" -> Color(0xFF60A5FA)
        else -> SdColors.TextMuted
    }
    Box(
        modifier = Modifier
            .width(44.dp)
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(9.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(ext, color = color, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold, fontSize = 10.sp)
    }
}

@Composable
fun EmptyStateCard(icon: ImageVector, title: String, subtitle: String) {
    SdCard(padding = 22.dp) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(SdColors.SurfaceGlass)
                    .border(1.dp, SdColors.BorderHairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = SdColors.TextMuted, modifier = Modifier.size(22.dp))
            }
            Text(title, fontWeight = FontWeight.SemiBold, color = SdColors.TextPrimary, fontSize = 14.sp)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Area-filled real-time throughput sparkline with gridlines & glowing tip.
 */
@Composable
fun ThroughputSparkline(historyMbps: List<Float>, modifier: Modifier = Modifier) {
    if (historyMbps.size < 2) return
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF070C17))
            .border(1.dp, SdColors.Border, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 7.dp)
    ) {
        val maxVal = (historyMbps.maxOrNull() ?: 1f).coerceAtLeast(1f)
        val stepX = size.width / (historyMbps.size - 1).coerceAtLeast(1)

        // Subtle horizontal gridlines
        listOf(0.25f, 0.5f, 0.75f).forEach { f ->
            val gy = size.height * f
            drawLine(Color(0xFF19243B), Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
        }

        val linePath = Path()
        val fillPath = Path()
        historyMbps.forEachIndexed { idx, v ->
            val x = idx * stepX
            val y = size.height - ((v / maxVal) * size.height).coerceIn(0f, size.height)
            if (idx == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, size.height)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(size.width, size.height)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(listOf(SdColors.Emerald.copy(alpha = 0.34f), Color.Transparent)),
        )
        drawPath(
            path = linePath,
            color = SdColors.EmeraldGlow,
            style = Stroke(width = 3.2f, cap = StrokeCap.Round),
        )
        val lastY = size.height - ((historyMbps.last() / maxVal) * size.height).coerceIn(0f, size.height)
        drawCircle(color = SdColors.EmeraldGlow.copy(alpha = 0.3f), radius = 10f, center = Offset(size.width, lastY))
        drawCircle(color = SdColors.EmeraldGlow, radius = 4.5f, center = Offset(size.width, lastY))
    }
}
