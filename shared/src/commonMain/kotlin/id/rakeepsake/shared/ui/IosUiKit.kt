package id.rakeepsake.shared.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private val IosGroupShape = RoundedCornerShape(22.dp)
private val IosPopupShape = RoundedCornerShape(28.dp)
private val IosInnerCardShape = RoundedCornerShape(18.dp)
private val IosPopupEnterSpring = spring<Float>(dampingRatio = 0.86f, stiffness = Spring.StiffnessMedium)

private val IosDarkGroupBorder = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.14f),
        Color.White.copy(alpha = 0.04f),
    ),
)

private val IosFloatingPopupSurfaceBrush = Brush.verticalGradient(
    colors = listOf(
        Color(0xFF28201D),
        Color(0xFF1E1815),
        Color(0xFF171210),
    ),
)

private val IosFloatingPopupRimBrush = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.22f),
        Color.White.copy(alpha = 0.06f),
    ),
)

/** Label seksi gaya iOS grouped table view. */
@Composable
fun IosSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text.uppercase(),
        modifier = modifier.padding(horizontal = 24.dp),
        style = MaterialTheme.typography.labelSmall.copy(
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.7.sp,
        ),
        color = Ra.colors.textMuted,
    )
}

/** Kontainer grup pengaturan inset bergaya iOS UI Kit (sudut membulat + rim specular halus, ramah GPU). */
@Composable
fun IosSettingGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = Ra.colors.surface,
        shape = IosGroupShape,
        border = BorderStroke(0.9.dp, IosDarkGroupBorder),
        modifier = modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth(),
    ) {
        Column(content = content)
    }
}

/** Pembatas hairline inset di dalam [IosSettingGroup]. */
@Composable
fun IosSettingInsetDivider() {
    HorizontalDivider(
        color = Ra.colors.outline.copy(alpha = 0.36f),
        thickness = 0.6.dp,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
}

/** Switch gaya Cupertino (iOS pill toggle) yang menganimasikan posisi & warna di fase draw (`graphicsLayer` / `drawBehind`). */
@Composable
fun IosToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    labelDesc: String = "",
    activeTrackColor: Color = Ra.colors.sun,
    modifier: Modifier = Modifier,
) {
    val thumbFraction by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "ios_switch_frac",
    )
    val inactiveTrackColor = Color(0xFF342C28)
    val borderColor = if (checked) activeTrackColor else Color.White.copy(alpha = 0.14f)

    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 52.dp)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Switch,
                onClick = { onCheckedChange(!checked) },
            )
            .semantics {
                if (labelDesc.isNotBlank()) contentDescription = labelDesc
                stateDescription = if (checked) "aktif" else "nonaktif"
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 50.dp, height = 30.dp)
                .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
                .drawBehind {
                    val corner = size.height / 2f
                    drawRoundRect(
                        color = inactiveTrackColor,
                        cornerRadius = CornerRadius(corner, corner),
                    )
                    if (thumbFraction > 0.01f) {
                        drawRoundRect(
                            color = activeTrackColor,
                            alpha = thumbFraction,
                            cornerRadius = CornerRadius(corner, corner),
                        )
                    }
                    // Border tipis luar agar kontras tetap tinggi di layar gelap
                    drawRoundRect(
                        color = borderColor.copy(alpha = 0.45f),
                        cornerRadius = CornerRadius(corner, corner),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 0.9.dp.toPx()),
                    )
                    val pad = 3.dp.toPx()
                    val thumbDiameter = size.height - pad * 2f
                    val travel = size.width - pad * 2f - thumbDiameter
                    val thumbLeft = pad + travel * thumbFraction
                    // Bayangan lembut di bawah thumb
                    drawCircle(
                        color = Color.Black.copy(alpha = 0.24f),
                        radius = thumbDiameter / 2f,
                        center = Offset(thumbLeft + thumbDiameter / 2f, pad + thumbDiameter / 2f + 1.dp.toPx()),
                    )
                    drawCircle(
                        color = Color.White,
                        radius = thumbDiameter / 2f,
                        center = Offset(thumbLeft + thumbDiameter / 2f, pad + thumbDiameter / 2f),
                    )
                },
        )
    }
}

/** Baris pengaturan gaya iOS UI Kit yang bersih & ringan (tanpa ikon baris) dengan nilai kanan, chevron, atau Cupertino switch. */
@Composable
fun IosSettingRow(
    title: String,
    subtitle: String? = null,
    value: String? = null,
    valueColor: Color? = null,
    showChevron: Boolean = false,
    toggle: Boolean? = null,
    toggleValue: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    onToggle: ((Boolean) -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled) { onClick() } else Modifier)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) Ra.colors.text else Ra.colors.textMuted.copy(alpha = 0.65f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                    color = if (enabled) Ra.colors.textMuted else Ra.colors.textMuted.copy(alpha = 0.52f),
                )
            }
        }
        if (toggle != null && onToggle != null) {
            Spacer(Modifier.width(10.dp))
            IosToggleSwitch(
                checked = toggleValue,
                onCheckedChange = onToggle,
                enabled = enabled,
                labelDesc = title,
            )
        } else if (!value.isNullOrBlank() || showChevron) {
            Spacer(Modifier.width(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!value.isNullOrBlank()) {
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = valueColor ?: Ra.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showChevron) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = Ra.colors.textMuted.copy(alpha = 0.72f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

/**
 * Kontainer popup melayang bergaya iOS UI Kit (Cupertino Floating Card):
 * menggunakan permukaan gradien obsidian + rim specular tipis & animasi skala/alpha lewat `graphicsLayer`
 * (tanpa blur berlebih agar tetap mulus 60fps di perangkat mid-range).
 */
@Composable
fun IosFloatingPopupDialog(
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    scrollable: Boolean = true,
    maxWidth: Dp = 420.dp,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val enterAnim = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        enterAnim.animateTo(1f, animationSpec = IosPopupEnterSpring)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .widthIn(max = maxWidth)
                .graphicsLayer {
                    val p = enterAnim.value
                    alpha = p.coerceIn(0f, 1f)
                    val s = 0.93f + 0.07f * p
                    scaleX = s
                    scaleY = s
                    translationY = (1f - p) * 14.dp.toPx()
                }
                .clip(IosPopupShape)
                .background(IosFloatingPopupSurfaceBrush)
                .border(1.dp, IosFloatingPopupRimBrush, IosPopupShape),
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 18.dp, vertical = 16.dp)
                    .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = Ra.colors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                                color = Ra.colors.textMuted,
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(Ra.colors.surfaceHigh.copy(alpha = 0.85f))
                                .border(0.75.dp, Color.White.copy(alpha = 0.12f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Tutup",
                                tint = Ra.colors.textSecondary,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }

                content()

                if (footer != null) {
                    footer()
                }
            }
        }
    }
}

@Immutable
data class IosOptionItem<T>(
    val value: T,
    val title: String,
    val subtitle: String? = null,
    val badge: String? = null,
)

/**
 * Popup pilihan melayang bergaya iOS (inset grouped list dengan checkmark emas pada opsi terpilih).
 * Dipakai untuk pemilih Interval Cek, Kualitas Rekaman, dll. tanpa dropdown Material kaku.
 */
@Composable
fun <T> IosFloatingOptionPickerDialog(
    title: String,
    subtitle: String? = null,
    options: List<IosOptionItem<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    IosFloatingPopupDialog(
        title = title,
        subtitle = subtitle,
        onDismiss = onDismiss,
        scrollable = true,
        footer = {
            Surface(
                onClick = onDismiss,
                color = Ra.colors.surfaceHigh.copy(alpha = 0.85f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.09f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = "Batal",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = Ra.colors.textSecondary,
                    )
                }
            }
        },
    ) {
        Surface(
            color = Ra.colors.surfaceAlt,
            shape = IosInnerCardShape,
            border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.08f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                options.forEachIndexed { idx, opt ->
                    val isSelected = opt.value == selectedValue
                    if (idx > 0) {
                        HorizontalDivider(
                            color = Ra.colors.outline.copy(alpha = 0.34f),
                            thickness = 0.6.dp,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (isSelected) Ra.colors.sunDim.copy(alpha = 0.52f) else Color.Transparent)
                            .clickable { onSelect(opt.value) }
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = opt.title,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                    ),
                                    color = if (isSelected) Ra.colors.sun else Ra.colors.text,
                                )
                                if (!opt.badge.isNullOrBlank()) {
                                    Surface(
                                        color = if (isSelected) Ra.colors.sunSoft else Ra.colors.surfaceHigh,
                                        shape = RoundedCornerShape(8.dp),
                                    ) {
                                        Text(
                                            text = opt.badge,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                            color = if (isSelected) Ra.colors.sun else Ra.colors.textMuted,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                            if (!opt.subtitle.isNullOrBlank()) {
                                Text(
                                    text = opt.subtitle,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                                    color = if (isSelected) Ra.colors.textSecondary else Ra.colors.textMuted,
                                )
                            }
                        }
                        if (isSelected) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(Ra.colors.sun),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = "Terpilih",
                                    tint = Ra.colors.onSun,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
