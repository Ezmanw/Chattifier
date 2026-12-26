package com.ethan.localagent.ui.code

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ethan.localagent.agent.OpenCodeModel
import com.ethan.localagent.agent.OpenCodeState
import com.ethan.localagent.data.CodeEngine
import com.ethan.localagent.data.ModelEntry
import com.ethan.localagent.data.Settings

/** Everything the engine picker shows, so it can be previewed without a phone. */
data class EngineChoices(
    val local: List<ModelEntry> = emptyList(),
    val localId: String? = null,
    val openCode: OpenCodeState = OpenCodeState.NotInstalled,
    val openCodeModels: List<OpenCodeModel> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val shellReady: Boolean = true,
)

@Composable
fun EngineSheet(
    settings: Settings, choices: EngineChoices, onEngine: (CodeEngine) -> Unit, onLocal: (String) -> Unit, onOpenCode: (String) -> Unit,
    onInstall: () -> Unit, onRefresh: () -> Unit, onDismiss: () -> Unit,
) = ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
    EngineSheetContent(settings, choices, onEngine, onLocal, onOpenCode, onInstall, onRefresh)
}

@Composable
fun EngineSheetContent(
    settings: Settings, choices: EngineChoices, onEngine: (CodeEngine) -> Unit, onLocal: (String) -> Unit, onOpenCode: (String) -> Unit,
    onInstall: () -> Unit, onRefresh: () -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Who does the work?", style = MaterialTheme.typography.titleLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
            CodeEngine.entries.forEachIndexed { i, e ->
                ToggleButton(
                    checked = settings.codeEngine == e, onCheckedChange = { onEngine(e) },
                    shapes = if (i == 0) ButtonGroupDefaults.connectedLeadingButtonShapes() else ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                ) {
                    Icon(if (e == CodeEngine.LOCAL) Icons.Rounded.Smartphone else Icons.Rounded.Cloud, null, Modifier.size(20.dp))
                    Text(e.label, Modifier.padding(start = 8.dp, top = 6.dp, bottom = 6.dp))
                }
            }
        }
        AnimatedContent(settings.codeEngine, label = "engine") { engine ->
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (engine == CodeEngine.LOCAL) {
                    Text("Private and works offline. Small models are best at small jobs.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (choices.local.isEmpty()) Text("No text model installed yet. Get one from the Models tab.", style = MaterialTheme.typography.bodyLarge)
                    else Options(choices.local.map { Triple(it.id, it.name, if (it.vision) "Can see screenshots" else null) }, choices.localId, onLocal)
                } else OpenCodePane(settings, choices, onOpenCode, onInstall, onRefresh)
            }
        }
    }
}

@Composable
private fun OpenCodePane(settings: Settings, c: EngineChoices, onPick: (String) -> Unit, onInstall: () -> Unit, onRefresh: () -> Unit) {
    Text("The OpenCode agent with its free online models. Much better at whole projects, and needs no account.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer, shape = MaterialTheme.shapes.medium) {
        Text("Your messages and the code it reads leave this phone. Some free models keep them for training, so don't use it on anything private. OpenCode limits free use.", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
    }
    when (val s = c.openCode) {
        is OpenCodeState.Installing -> {
            LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            Text(s.line, style = MaterialTheme.typography.bodySmall, maxLines = 1)
        }
        is OpenCodeState.Installed -> {
            if (c.loading) { LinearWavyProgressIndicator(Modifier.fillMaxWidth()); Text("Asking OpenCode which models are free today…", style = MaterialTheme.typography.bodySmall) }
            c.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (c.openCodeModels.isNotEmpty()) Options(
                c.openCodeModels.map { m -> Triple(m.id, m.name, listOfNotNull(if (m.free) "Free" else "Paid", "${m.context / 1000}K memory".takeIf { m.context > 0 }).joinToString(" · ")) },
                com.ethan.localagent.agent.OpenCode.pickModel(settings.openCodeModel, c.openCodeModels)?.id, onPick,
            )
            if (!c.loading) TextButton(onClick = onRefresh) { Icon(Icons.Rounded.Refresh, null, Modifier.size(20.dp)); Text("Refresh the list", Modifier.padding(start = 8.dp)) }
        }
        else -> {
            if (s is OpenCodeState.Failed) Text(s.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            if (!c.shellReady) Text("Set up the built-in Linux shell first. It's on the Code screen.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onInstall, enabled = c.shellReady, modifier = Modifier.fillMaxWidth()) { Text(if (s is OpenCodeState.Failed) "Try again" else "Install OpenCode (about 220 MB)", Modifier.padding(vertical = 6.dp)) }
        }
    }
}

@Composable
private fun Options(items: List<Triple<String, String, String?>>, selected: String?, onPick: (String) -> Unit) =
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(6.dp)) {
            items.forEach { (id, name, detail) ->
                val on = id == selected
                Surface(
                    color = if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { onPick(id) },
                ) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(on, null)
                        Column(Modifier.padding(start = 14.dp)) {
                            Text(name, style = MaterialTheme.typography.bodyLarge)
                            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
