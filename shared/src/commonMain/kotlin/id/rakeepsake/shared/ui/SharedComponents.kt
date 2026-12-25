package id.rakeepsake.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import id.rakeepsake.util.MediaType

@Composable
fun SharedPlatformBadge(platform: String) {
    val label = when (platform.uppercase()) {
        "TIKTOK" -> "TikTok"
        "TWITTER" -> "X"
        "INSTAGRAM" -> "Instagram"
        "SHOWROOM" -> "SHOWROOM"
        "IDN" -> "IDN"
        else -> platform
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Ra.colors.surfaceHigh,
        border = BorderStroke(1.dp, Ra.colors.outline),
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium,
            color = Ra.colors.textSecondary,
        )
    }
}

@Composable
fun SharedMediaBadge(type: MediaType) {
    val (fg, bg, label) = when (type) {
        MediaType.LIVE -> Triple(Ra.colors.live, Ra.colors.liveSoft, "● LIVE")
        MediaType.STORY -> Triple(Ra.colors.storyFg, Ra.colors.storyBg, "STORY")
        MediaType.POST -> Triple(Ra.colors.postFg, Ra.colors.postBg, "POSTINGAN")
        MediaType.PHOTO -> Triple(Ra.colors.photoFg, Ra.colors.photoBg, "FOTO")
        MediaType.AUDIO -> Triple(Ra.colors.audioFg, Ra.colors.audioBg, "AUDIO")
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = fg,
        )
    }
}

@Composable
fun SharedAccountAvatar(
    displayName: String,
    avatarUrl: String? = null,
    size: Dp = 44.dp,
    accent: Color? = null,
) {
    val bgColor = accent ?: Ra.colors.sunDim
    val fgColor = if (accent != null) Color.White else Ra.colors.sun
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        val letter = displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        Text(
            text = letter,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = fgColor,
        )
        if (!avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = avatarUrl,
                contentDescription = displayName,
                modifier = Modifier.size(size).clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

@Composable
fun SharedSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = Ra.colors.textMuted,
    )
}

@Composable
fun SharedStatCard(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = if (highlight) Ra.colors.sunDim else Ra.colors.surface,
        border = BorderStroke(1.dp, if (highlight) Ra.colors.sun.copy(alpha = 0.45f) else Ra.colors.outline),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = if (highlight) Ra.colors.sun else Ra.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = Ra.colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun SharedEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = Ra.colors.surface,
        border = BorderStroke(1.dp, Ra.colors.outline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Ra.colors.sunDim),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, tint = Ra.colors.sun, modifier = Modifier.size(28.dp))
            }
            Spacer(Modifier.height(14.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onAction,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
fun SharedSecretField(
    label: String,
    placeholder: String,
    helper: String,
    value: String,
    onSave: (String) -> Unit,
) {
    var draft by remember(value) { mutableStateOf(value) }
    var visible by remember { mutableStateOf(false) }
    val modified = draft.trim() != value.trim()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = Ra.colors.text)
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            placeholder = {
                Text(
                    placeholder,
                    style = MaterialTheme.typography.bodySmall,
                    color = Ra.colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            singleLine = true,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = null,
                        tint = Ra.colors.textSecondary,
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(helper, style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (value.isNotBlank()) {
                TextButton(onClick = {
                    draft = ""
                    onSave("")
                }) {
                    Text("Hapus", color = Ra.colors.danger)
                }
                Spacer(Modifier.width(6.dp))
            }
            Button(
                onClick = { onSave(draft.trim()) },
                enabled = modified,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
            ) {
                Text("Simpan")
            }
        }
    }
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${kb.toInt().coerceAtLeast(1)} KB"
    val mb = kb / 1024.0
    if (mb < 1024.0) {
        val tenths = (mb * 10).toInt()
        return "${tenths / 10}.${tenths % 10} MB"
    }
    val gb = mb / 1024.0
    val hundredths = (gb * 100).toInt()
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')} GB"
}

/**
 * Menampilkan daftar terstruktur fitur baru & perubahan dari rilis aplikasi di popup update Android & iOS.
 */
@Composable
fun SharedUpdateChangelogBox(
    versionName: String,
    changelog: String,
    containerColor: Color = Ra.colors.surface,
    maxHeight: Dp = 260.dp,
) {
    val lines = remember(changelog) {
        changelog.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 84.dp, max = maxHeight),
    ) {
        Column(
            modifier = Modifier.padding(12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = "Apa yang Baru di v$versionName:",
                style = MaterialTheme.typography.labelLarge,
                color = Ra.colors.sun,
            )
            Spacer(Modifier.height(2.dp))
            lines.forEachIndexed { idx, line ->
                val isHeader = !line.startsWith("•") && line.endsWith(":") && line.length <= 48
                when {
                    isHeader -> {
                        if (idx > 0) Spacer(Modifier.height(4.dp))
                        Text(
                            text = line,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = Ra.colors.sun,
                        )
                    }
                    line.startsWith("• ") -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                color = Ra.colors.sun,
                            )
                            Text(
                                text = line.removePrefix("• ").trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = Ra.colors.textSecondary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    else -> {
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textSecondary,
                        )
                    }
                }
            }
        }
    }
}
