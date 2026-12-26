package com.ethan.localagent.ui.code

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Adb
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethan.localagent.app
import com.ethan.localagent.data.PermissionMode
import com.ethan.localagent.data.Settings
import com.ethan.localagent.phone.ScreenService
import com.ethan.localagent.shell.ShellState
import com.ethan.localagent.ui.components.GroupCard
import com.ethan.localagent.ui.components.LinkRow
import com.ethan.localagent.ui.components.SectionTitle
import com.ethan.localagent.ui.components.SwitchRow
import kotlinx.coroutines.launch

@Composable
fun CodeSettingsScreen(settings: Settings, onBack: () -> Unit, onOpenActivation: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    fun update(f: (Settings) -> Settings) = scope.launch { ctx.app.prefs.update(f) }
    val screen by ScreenService.active.collectAsStateWithLifecycle()
    val shell by ctx.app.shell.state.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Code settings") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle("What it may do without asking")
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
                Column(Modifier.padding(4.dp)) {
                    PermissionMode.entries.forEach { mode ->
                        val on = settings.permissionMode == mode
                        Surface(
                            color = if (on) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { update { it.copy(permissionMode = mode) } },
                        ) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = on, onClick = null)
                                Column(Modifier.padding(start = 12.dp)) {
                                    Text(mode.title, style = MaterialTheme.typography.bodyLarge)
                                    Text(mode.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
            if (settings.permissionMode == PermissionMode.ALWAYS) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = RoundedCornerShape(16.dp)) {
                    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Rounded.Warning, null)
                        Text(
                            "The agent will edit files and run any command without asking. Commands can reach the rest of your phone's storage too, so keep backups.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            Text("Always allowed commands", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                settings.allowedCommands.sorted().forEach { cmd ->
                    InputChip(
                        selected = false,
                        onClick = { update { it.copy(allowedCommands = it.allowedCommands - cmd) } },
                        label = { Text(cmd, fontFamily = FontFamily.Monospace) },
                        trailingIcon = { Icon(Icons.Rounded.Close, "Remove $cmd") },
                    )
                }
                InputChip(selected = false, onClick = { adding = true }, label = { Text("Add") }, leadingIcon = { Icon(Icons.Rounded.Add, null) })
            }

            SectionTitle("Phone and internet")
            GroupCard {
                SwitchRow("Let it use the internet", "Search the web and read pages", settings.webAccess) { v -> update { it.copy(webAccess = v) } }
                SwitchRow("Let it use your phone", "Read the screen, tap, type and open apps. Works with on-device models.", settings.phoneControl) { v ->
                    update { it.copy(phoneControl = v) }
                    if (v && screen == null) scope.launch { ctx.app.phone.enableThroughAdb() }
                }
                AnimatedVisibility(settings.phoneControl) {
                    if (screen != null) LinkRow(Icons.Rounded.CheckCircle, "Screen access is on", "Turn it off any time in Accessibility settings", ctx.app.phone::openAccessibilitySettings)
                    else LinkRow(Icons.Rounded.TouchApp, "Turn on screen access", "Accessibility › Chattifier phone control. If it's greyed out, open App info › ⋮ › Allow restricted settings first.", ctx.app.phone::openAccessibilitySettings)
                }
            }

            SectionTitle("Background")
            GroupCard {
                SwitchRow("Keep working with the screen off", "Shows a notification while it runs", settings.keepWorking) { v -> update { it.copy(keepWorking = v) } }
                SwitchRow("Notify when it needs me", "Approve commands from the notification", settings.notifyApprovals) { v -> update { it.copy(notifyApprovals = v) } }
                LinkRow(Icons.Rounded.Adb, "Background access", "Pair once to lift Android's battery limits", onOpenActivation)
            }

            SectionTitle("Built-in Linux")
            GroupCard {
                LinkRow(Icons.Rounded.Terminal, "Alpine Linux shell", if (shell == ShellState.Ready) "Ready · git, python, node, ripgrep" else "Not installed. Set it up from the Code screen.", null)
            }
            Spacer(Modifier.size(24.dp))
        }
    }

    if (adding) {
        var cmd by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text("Always allow a command") },
            text = { OutlinedTextField(cmd, { cmd = it.trim() }, label = { Text("e.g. npm") }, singleLine = true) },
            confirmButton = { TextButton(onClick = { if (cmd.isNotBlank()) update { it.copy(allowedCommands = it.allowedCommands + cmd) }; adding = false }) { Text("Add") } },
            dismissButton = { TextButton(onClick = { adding = false }) { Text("Cancel") } },
        )
    }
}
