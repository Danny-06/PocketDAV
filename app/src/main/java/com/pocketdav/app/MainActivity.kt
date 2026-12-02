package com.pocketdav.app

import android.Manifest
import androidx.activity.compose.BackHandler
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pocketdav.app.data.ServerStatus
import com.pocketdav.app.ui.ActivityScreen
import com.pocketdav.app.ui.FolderPickerDialog
import com.pocketdav.app.ui.HomeScreen
import com.pocketdav.app.ui.LocalSnackbar
import com.pocketdav.app.ui.MainViewModel
import com.pocketdav.app.ui.SettingsScreen
import com.pocketdav.app.ui.hasStorageAccess
import com.pocketdav.app.ui.openAllFilesAccessSettings
import com.pocketdav.app.ui.theme.PocketDavTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PocketDavTheme { PocketDavApp() }
        }
    }
}

@Composable
private fun PocketDavApp(vm: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val info by vm.info.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    val log by vm.log.collectAsStateWithLifecycle()

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showPicker by rememberSaveable { mutableStateOf(false) }
    var storageGranted by remember { mutableStateOf(hasStorageAccess(context)) }
    var seenLogId by rememberSaveable { mutableLongStateOf(0L) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { storageGranted = hasStorageAccess(context) }

    val legacyStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        storageGranted = hasStorageAccess(context)
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun requestStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            openAllFilesAccessSettings(context)
        } else {
            legacyStorage.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    fun toggle() {
        if (vm.isActive()) {
            vm.stop(); return
        }
        if (!hasStorageAccess(context)) {
            requestStorage(); return
        }
        if (settings.requireAuth && (settings.username.isBlank() || settings.password.isBlank())) {
            tab = 2
            scope.launch { snackbar.showSnackbar("Set a username and password first") }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        vm.start()
    }

    // Back never leaves the app: other tabs return to Home, and on Home it does nothing.
    // Use the Home or Recents gesture to switch apps.
    BackHandler {
        if (tab != 0) tab = 0
    }

    val locked = info.status == ServerStatus.RUNNING || info.status == ServerStatus.STARTING
    if (tab == 1) seenLogId = log.firstOrNull()?.id ?: seenLogId
    val unseen = log.count { it.id > seenLogId && it.method in setOf("GET", "PUT", "DELETE", "MKCOL", "MOVE", "COPY") }

    CompositionLocalProvider(LocalSnackbar provides snackbar) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(
                        selected = tab == 0, onClick = { tab = 0 },
                        icon = { Icon(Icons.Rounded.Home, null) }, label = { Text("Home") },
                    )
                    NavigationBarItem(
                        selected = tab == 1, onClick = { tab = 1 },
                        icon = {
                            BadgedBox(badge = { if (unseen > 0 && tab != 1) Badge { Text(if (unseen > 99) "99+" else "$unseen") } }) {
                                Icon(Icons.Rounded.History, null)
                            }
                        },
                        label = { Text("Activity") },
                    )
                    NavigationBarItem(
                        selected = tab == 2, onClick = { tab = 2 },
                        icon = { Icon(Icons.Rounded.Settings, null) }, label = { Text("Settings") },
                    )
                }
            },
        ) { padding ->
            AnimatedContent(
                targetState = tab,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                modifier = Modifier
                    .padding(bottom = padding.calculateBottomPadding())
                    .consumeWindowInsets(PaddingValues(bottom = padding.calculateBottomPadding())),
                label = "tabs",
            ) { current ->
                when (current) {
                    0 -> HomeScreen(
                        info = info,
                        settings = settings,
                        stats = stats,
                        storageGranted = storageGranted,
                        onToggle = ::toggle,
                        onGrantStorage = ::requestStorage,
                        onPickFolder = {
                            if (locked) scope.launch { snackbar.showSnackbar("Turn sharing off to change the folder") }
                            else showPicker = true
                        },
                        onOpenSettings = { tab = 2 },
                    )
                    1 -> ActivityScreen(log = log, onClear = { vm.clearLog() })
                    else -> SettingsScreen(
                        settings = settings,
                        locked = locked,
                        onUpdate = vm::update,
                        onPickFolder = { if (!locked) showPicker = true },
                    )
                }
            }
        }
    }

    if (showPicker) {
        FolderPickerDialog(
            initialPath = settings.rootPath,
            onDismiss = { showPicker = false },
            onPicked = { path ->
                vm.update { it.copy(rootPath = path) }
                showPicker = false
            },
        )
    }
}
