package com.pocketdav.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.TipsAndUpdates
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.pocketdav.app.BuildConfig
import com.pocketdav.app.data.AppSettings
import com.pocketdav.app.data.SettingsRepository

private const val LARGE_FILES_CMD =
    "Set-ItemProperty -Path HKLM:\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters -Name FileSizeLimitInBytes -Value 0xFFFFFFFF; Restart-Service WebClient"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    locked: Boolean,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onPickFolder: () -> Unit,
) {
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }) }) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (locked) {
                item {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Info, null)
                            Spacer(Modifier.width(12.dp))
                            Text("Turn sharing off to change these settings.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            item {
                SectionCard("Sharing", Icons.Rounded.Folder) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !locked, onClick = onPickFolder)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Shared folder", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                prettyPath(settings.rootPath),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = onPickFolder, enabled = !locked) { Text("Change") }
                    }
                    Spacer(Modifier.height(8.dp))
                    SwitchRow(
                        "Read-only",
                        "Your PC can open and copy files, but can't change or delete them",
                        settings.readOnly, !locked,
                    ) { v -> onUpdate { it.copy(readOnly = v) } }
                }
            }

            item {
                SectionCard("Sign-in", Icons.Rounded.Lock) {
                    SwitchRow(
                        "Require a password",
                        "Recommended on shared or public Wi-Fi",
                        settings.requireAuth, !locked,
                    ) { v -> onUpdate { it.copy(requireAuth = v) } }
                    if (settings.requireAuth) {
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = settings.username,
                            onValueChange = { v -> onUpdate { it.copy(username = v.filterNot { c -> c.isWhitespace() || c == ':' }) } },
                            label = { Text("Username") },
                            singleLine = true,
                            enabled = !locked,
                            isError = settings.username.isEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        var visible by rememberSaveable { mutableStateOf(false) }
                        OutlinedTextField(
                            value = settings.password,
                            onValueChange = { v -> onUpdate { it.copy(password = v.filterNot { c -> c.isWhitespace() }) } },
                            label = { Text("Password") },
                            singleLine = true,
                            enabled = !locked,
                            isError = settings.password.isEmpty(),
                            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            trailingIcon = {
                                Row {
                                    IconButton(onClick = { visible = !visible }) {
                                        Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Show password")
                                    }
                                    IconButton(
                                        onClick = { onUpdate { it.copy(password = SettingsRepository.generatePassword()) }; visible = true },
                                        enabled = !locked,
                                    ) { Icon(Icons.Rounded.Refresh, "Generate new password") }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                SectionCard("Network", Icons.Rounded.Lan) {
                    var portText by rememberSaveable(settings.port) { mutableStateOf(settings.port.toString()) }
                    val portValue = portText.toIntOrNull()
                    val portValid = portValue != null && portValue in 1024..65535
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { v ->
                            portText = v.filter(Char::isDigit).take(5)
                            portText.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { p -> onUpdate { it.copy(port = p) } }
                        },
                        label = { Text("Port") },
                        supportingText = { Text(if (portValid) "Default is 8080" else "Use a number from 1024 to 65535") },
                        isError = !portValid,
                        singleLine = true,
                        enabled = !locked,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    DriveLetterField("WebDAV drive letter (used in the commands and scripts)", settings.driveLetter, !locked) { l -> onUpdate { it.copy(driveLetter = l) } }
                }
            }

            item {
                SectionCard("Fast drive (SMB)", Icons.Rounded.Bolt) {
                    SwitchRow(
                        "Also share over SMB",
                        "Faster, and videos play at once. Needs Windows 11 24H2 or newer. Always uses the username and password above.",
                        settings.smbEnabled, !locked,
                    ) { v -> onUpdate { it.copy(smbEnabled = v) } }
                    if (settings.smbEnabled) {
                        Spacer(Modifier.height(12.dp))
                        var smbPortText by rememberSaveable(settings.smbPort) { mutableStateOf(settings.smbPort.toString()) }
                        val smbPortValid = smbPortText.toIntOrNull()?.let { it in 1024..65535 && it != settings.port } == true
                        OutlinedTextField(
                            value = smbPortText,
                            onValueChange = { v ->
                                smbPortText = v.filter(Char::isDigit).take(5)
                                smbPortText.toIntOrNull()?.takeIf { it in 1024..65535 && it != settings.port }
                                    ?.let { p -> onUpdate { it.copy(smbPort = p) } }
                            },
                            label = { Text("SMB port") },
                            supportingText = { Text(if (smbPortValid) "Default is 4450" else "Use a number from 1024 to 65535, different from the WebDAV port") },
                            isError = !smbPortValid,
                            singleLine = true,
                            enabled = !locked,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        DriveLetterField("SMB drive letter (used in the commands and scripts)", settings.smbDriveLetter, !locked) { l -> onUpdate { it.copy(smbDriveLetter = l) } }
                    }
                }
            }

            item {
                SectionCard("Windows tips", Icons.Rounded.TipsAndUpdates) {
                    Text("Copying files bigger than 50 MB", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Windows limits WebDAV files to 50 MB by default. Run this once in PowerShell as Administrator to raise the limit to 4 GB:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    CopyField("PowerShell (Admin)", LARGE_FILES_CMD)
                    Spacer(Modifier.height(16.dp))
                    Text("Big videos take long to open?", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Windows downloads the whole file from a WebDAV drive before any app can play it. Use the fast drive (SMB) instead, which plays at once. " +
                            "Without SMB: " +
                            "open the web browser address shown on Home and click the video. " +
                            "In VLC, use Media → Open Network Stream with the file's web address.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    Text("First connection is slow?", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "In Windows Settings → Network & internet → Proxy, turn off “Automatically detect settings”. Windows otherwise waits for a proxy lookup on every connection.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    Text("“The network path was not found”", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Make sure the phone and PC are on the same network and that the WebClient service is running: open PowerShell as Administrator and run “Start-Service WebClient”.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item {
                Text(
                    "PocketDAV ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DriveLetterField(label: String, letter: String, enabled: Boolean, onPick: (String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { if (enabled) expanded = it }) {
        OutlinedTextField(
            value = "$letter:",
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ('D'..'Z').forEach { c ->
                DropdownMenuItem(text = { Text("$c:") }, onClick = { onPick(c.toString()); expanded = false })
            }
        }
    }
}
