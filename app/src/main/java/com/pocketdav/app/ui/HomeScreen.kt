package com.pocketdav.app.ui

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.North
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.South
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.pocketdav.app.data.AppSettings
import com.pocketdav.app.data.ServerInfo
import com.pocketdav.app.data.ServerStatus
import com.pocketdav.app.data.TransferStats
import kotlinx.coroutines.delay
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    info: ServerInfo,
    settings: AppSettings,
    stats: TransferStats,
    storageGranted: Boolean,
    onToggle: () -> Unit,
    onGrantStorage: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Pocket", fontWeight = FontWeight.Bold)
                    Text("DAV", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                }
            })
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp, bottom = 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!storageGranted) item { PermissionCard(onGrantStorage) }
            item { StatusCard(info, settings, onToggle) }
            if (info.status == ServerStatus.ERROR && info.error != null) {
                item { ErrorCard(info.error) }
            }
            if (info.status == ServerStatus.RUNNING) {
                item { StatsRow(info, stats) }
                item { ConnectCard(info, settings) }
            } else {
                item { ShareSummaryCard(settings, onPickFolder, onOpenSettings) }
            }
        }
    }
}

@Composable
private fun StatusCard(info: ServerInfo, settings: AppSettings, onToggle: () -> Unit) {
    val running = info.status == ServerStatus.RUNNING
    val starting = info.status == ServerStatus.STARTING
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(if (running) scheme.primaryContainer else scheme.surfaceContainerHigh, label = "c")
    val buttonColor by animateColorAsState(if (running) scheme.primary else scheme.surfaceContainerHighest, label = "b")
    val iconColor by animateColorAsState(if (running) scheme.onPrimary else scheme.onSurfaceVariant, label = "i")
    val onContainer = if (running) scheme.onPrimaryContainer else scheme.onSurface

    Card(
        shape = RoundedCornerShape(32.dp),
        colors = CardDefaults.cardColors(containerColor = container),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 28.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(168.dp)) {
                if (running || starting) {
                    val pulse = rememberInfiniteTransition(label = "pulse")
                    val s by pulse.animateFloat(
                        0.75f, 1.05f,
                        infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart), label = "s",
                    )
                    val a by pulse.animateFloat(
                        0.45f, 0f,
                        infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart), label = "a",
                    )
                    Box(
                        Modifier
                            .size(168.dp)
                            .scale(s)
                            .graphicsLayer { alpha = a }
                            .clip(CircleShape)
                            .background(scheme.primary),
                    )
                }
                Surface(
                    onClick = onToggle,
                    shape = CircleShape,
                    color = buttonColor,
                    shadowElevation = if (running) 8.dp else 2.dp,
                    modifier = Modifier.size(120.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.PowerSettingsNew,
                            contentDescription = if (running) "Stop server" else "Start server",
                            tint = iconColor,
                            modifier = Modifier.size(56.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                when (info.status) {
                    ServerStatus.RUNNING -> "Sharing is on"
                    ServerStatus.STARTING -> "Starting…"
                    else -> "Sharing is off"
                },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = onContainer,
            )
            Spacer(Modifier.height(4.dp))
            val folderName = File(settings.rootPath).name.ifEmpty { "storage" }
            Text(
                if (running) "Your PC can now open “${prettyPath(info.rootPath).substringAfterLast('/')}”"
                else "Tap the button to share “${prettyPath(settings.rootPath).substringAfterLast('/').ifEmpty { folderName }}” with your PC",
                style = MaterialTheme.typography.bodyMedium,
                color = onContainer.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun StatsRow(info: ServerInfo, stats: TransferStats) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(info.startedAt) {
        while (true) {
            now = System.currentTimeMillis(); delay(1000)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StatTile("Uptime", formatDuration(now - info.startedAt), Icons.Rounded.Timer, Modifier.weight(1f))
        StatTile("To PC", formatBytes(stats.bytesOut), Icons.Rounded.North, Modifier.weight(1f))
        StatTile("From PC", formatBytes(stats.bytesIn), Icons.Rounded.South, Modifier.weight(1f))
        StatTile("Devices", stats.clients.size.toString(), Icons.Rounded.Devices, Modifier.weight(1f))
    }
}

@Composable
private fun ConnectCard(info: ServerInfo, settings: AppSettings) {
    val context = LocalContext.current
    var selected by rememberSaveable { mutableStateOf(0) }
    val addresses = info.addresses
    if (addresses.isEmpty()) {
        SectionCard("Connect from Windows", Icons.Rounded.Computer) {
            Text(
                "No network found. Connect this phone to the same Wi-Fi as your PC, or turn on the hotspot and join it from the PC.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }
    val address = addresses[selected.coerceIn(0, addresses.lastIndex)]
    val uncPath = "\\\\${address.ip}@${info.port}\\DavWWWRoot"
    val url = "http://${address.ip}:${info.port}/"
    val netUse = buildString {
        append("net use ${settings.driveLetter}: $uncPath")
        if (info.requireAuth) append(" /user:${settings.username} ${settings.password}")
        append(" /persistent:yes")
    }
    var showSteps by rememberSaveable { mutableStateOf(true) }

    SectionCard(
        "Connect from Windows",
        Icons.Rounded.Computer,
        trailing = {
            IconButton(onClick = {
                val text = buildString {
                    append("PocketDAV address: $uncPath\nBrowser: $url")
                    if (info.requireAuth) append("\nUser: ${settings.username}")
                }
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
                        "Send address to your PC",
                    ),
                )
            }) { Icon(Icons.Rounded.Share, contentDescription = "Share address") }
        },
    ) {
        if (addresses.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 12.dp)) {
                addresses.forEachIndexed { i, a ->
                    FilterChip(
                        selected = i == selected,
                        onClick = { selected = i },
                        label = { Text(a.label) },
                        leadingIcon = { Icon(Icons.Rounded.Lan, null, Modifier.size(18.dp)) },
                    )
                }
            }
        }
        if (info.smbPort > 0) {
            val smbCmd = "net use ${settings.smbDriveLetter}: \\\\${address.ip}\\${com.pocketdav.app.smb.SmbConfig.DEFAULT_SHARE}" +
                " /TCPPORT:${info.smbPort} /user:${settings.username} ${settings.password} /persistent:yes"
            Text("Fast drive (SMB)", style = MaterialTheme.typography.titleSmall)
            Text(
                "Best for videos and big files: plays at once, no size limit. Needs Windows 11 24H2 or newer. " +
                    "Paste this into PowerShell or Command Prompt:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
            )
            CopyField("Command for drive ${settings.smbDriveLetter}:", smbCmd, emphasize = true)
            Spacer(Modifier.height(16.dp))
            Text("Standard drive (WebDAV)", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
        } else if (info.smbError != null) {
            Text(
                "Fast drive (SMB) is off: ${info.smbError}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        CopyField("File Explorer address", uncPath, emphasize = info.smbPort == 0)
        Spacer(Modifier.height(8.dp))
        CopyField("Web browser address", url)
        Row(Modifier.padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Rounded.PlayCircle, null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp).padding(top = 1.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "Watching videos? Open the browser address: videos start instantly. " +
                    "From a WebDAV drive, Windows downloads the whole file first.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (info.requireAuth) {
            Spacer(Modifier.height(8.dp))
            CredentialsRow(settings)
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable { showSteps = !showSteps }
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Map it as a drive in File Explorer",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Icon(if (showSteps) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
        }
        AnimatedVisibility(showSteps, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column {
                StepRow(1, "On your PC, open File Explorer and click “This PC”.")
                StepRow(2, "Click ⋯ (See more) in the toolbar, then “Map network drive”.")
                StepRow(3, "Pick a drive letter and paste the File Explorer address into “Folder”.")
                if (info.requireAuth) {
                    StepRow(4, "Click Finish. When Windows asks, sign in with the username and password above and tick “Remember my credentials”.")
                } else {
                    StepRow(4, "Click Finish. Your phone now appears under “This PC”.")
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Shortcut: the shared folder contains “${com.pocketdav.app.service.WindowsTools.FOLDER}” with scripts you can " +
                        "double-click on the PC to connect a drive or lift the 50 MB limit. It disappears when sharing is turned off.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Just browsing? Paste the address into File Explorer's address bar instead.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
                    Icon(Icons.Rounded.Terminal, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("Or in PowerShell / Command Prompt", style = MaterialTheme.typography.labelLarge)
                }
                CopyField("Command", netUse)
            }
        }
    }
}

@Composable
private fun CredentialsRow(settings: AppSettings) {
    var visible by rememberSaveable { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Key, null, tint = MaterialTheme.colorScheme.onTertiaryContainer)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("Sign in as", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onTertiaryContainer)
                Text(
                    settings.username,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Text(
                    if (visible) settings.password else "•".repeat(settings.password.length.coerceAtMost(12)),
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (visible) "Hide password" else "Show password",
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }
    }
}

@Composable
private fun ShareSummaryCard(settings: AppSettings, onPickFolder: () -> Unit, onOpenSettings: () -> Unit) {
    SectionCard("What will be shared", Icons.Rounded.FolderOpen) {
        SummaryRow(Icons.Rounded.Folder, "Folder", prettyPath(settings.rootPath), onPickFolder, "Change")
        SummaryRow(
            if (settings.requireAuth) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
            "Sign-in",
            if (settings.requireAuth) "Password required (user “${settings.username}”)" else "Anyone on your network can connect",
            onOpenSettings, "Edit",
        )
        SummaryRow(
            Icons.Rounded.Lan, "Access",
            (if (settings.readOnly) "Read-only" else "Read & write") + " · port ${settings.port}",
            onOpenSettings, "Edit",
        )
    }
}

@Composable
private fun SummaryRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
    onClick: () -> Unit,
    action: String,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge)
        }
        TextButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun PermissionCard(onGrant: () -> Unit) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Folder, null, tint = MaterialTheme.colorScheme.onTertiaryContainer)
                Spacer(Modifier.width(12.dp))
                Text(
                    "Allow access to your files",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "PocketDAV needs “All files access” so your PC can see and change files on this phone. Files never leave your local network.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onGrant) { Text("Allow access") }
        }
    }
}

@Composable
private fun ErrorCard(message: String) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(Modifier.padding(20.dp)) {
            Icon(
                if (message.contains("port", true)) Icons.Rounded.Warning else Icons.Rounded.ErrorOutline,
                null, tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    "Couldn't start sharing",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}
