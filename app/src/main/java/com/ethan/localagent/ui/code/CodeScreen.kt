package com.ethan.localagent.ui.code

import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings as AndroidSettings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethan.localagent.agent.AgentEvent
import com.ethan.localagent.agent.AgentState
import com.ethan.localagent.agent.Approval
import com.ethan.localagent.agent.CodeSessionSummary
import com.ethan.localagent.agent.Decision
import com.ethan.localagent.agent.OpenCode
import com.ethan.localagent.agent.OpenCodeState
import com.ethan.localagent.agent.PlanStep
import com.ethan.localagent.app
import com.ethan.localagent.data.CodeEngine
import com.ethan.localagent.data.PermissionMode
import com.ethan.localagent.data.Settings
import com.ethan.localagent.phone.ScreenService
import com.ethan.localagent.shell.ShellState
import com.ethan.localagent.ui.components.ActionButton
import com.ethan.localagent.ui.components.AttachmentThumb
import com.ethan.localagent.ui.components.FollowEnd
import com.ethan.localagent.ui.components.JumpToLatest
import com.ethan.localagent.ui.components.MarkdownText
import com.ethan.localagent.ui.components.MessageField
import com.ethan.localagent.ui.components.RiseIn
import com.ethan.localagent.ui.components.SuggestionRow
import com.ethan.localagent.ui.onboarding.LogBox
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Turns a SAF tree URI on primary storage into the real path the Linux shell can use. */
fun treeUriToPath(uri: Uri): String? {
    val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    val (volume, rel) = docId.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    val root = if (volume.equals("primary", true)) "/storage/emulated/0" else "/storage/$volume"
    return if (rel.isEmpty()) root else "$root/$rel"
}

@Composable
fun CodeScreen(settings: Settings, onOpenSettings: () -> Unit, onOpenActivation: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val agent = ctx.app.agent
    val openCode = ctx.app.openCode
    val state by agent.state.collectAsStateWithLifecycle()
    val shell by ctx.app.shell.state.collectAsStateWithLifecycle()
    val shellLog by ctx.app.shell.log.collectAsStateWithLifecycle()
    val sessions by ctx.app.codeSessions.summaries.collectAsStateWithLifecycle()
    val models by ctx.app.models.models.collectAsStateWithLifecycle()
    val ocState by openCode.state.collectAsStateWithLifecycle()
    val ocModels by openCode.models.collectAsStateWithLifecycle()
    val phoneControl by ScreenService.active.collectAsStateWithLifecycle()
    var showSessions by rememberSaveable { mutableStateOf(false) }
    var showEngine by rememberSaveable { mutableStateOf(false) }
    var loadingModels by remember { mutableStateOf(false) }
    var modelError by remember { mutableStateOf<String?>(null) }
    // The agent needs text + tool calling, so speech-to-speech models aren't offered here.
    val codeModels = models.filterNot { it.speaksForItself }
    val codeModel = codeModels.firstOrNull { it.id == settings.codeModelId } ?: codeModels.firstOrNull { it.id == settings.activeModelId } ?: codeModels.firstOrNull()
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { treeUriToPath(it) }?.let { path -> scope.launch { ctx.app.prefs.update { s -> s.copy(codeFolder = path) } } }
    }
    fun update(f: (Settings) -> Settings) = scope.launch { ctx.app.prefs.update(f) }
    fun refreshModels() = scope.launch {
        loadingModels = true; modelError = null
        runCatching { openCode.refreshModels(settings.codeFolder ?: "/root", settings) }.onFailure { modelError = it.message }
        loadingModels = false
    }

    // Coming back from system settings has to re-check this, so it's read on every resume.
    var allFiles by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) { allFiles = Environment.isExternalStorageManager(); onPauseOrDispose {} }

    CodeContent(
        state = state, settings = settings,
        engineName = if (settings.codeEngine == CodeEngine.OPENCODE) OpenCode.pickModel(settings.openCodeModel, ocModels)?.name ?: "OpenCode" else codeModel?.name ?: "Choose a model",
        setup = {
            if (!allFiles) InfoCard(
                Icons.Rounded.FolderOpen, "Let the agent reach your folders", "Code mode works on real files, so it needs All files access.",
                action = "Allow" to { ctx.startActivity(Intent(AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))) },
            )
            if (shell != ShellState.Ready && shell != ShellState.Unsupported) ShellCard(shell, shellLog, onInstall = ctx.app.shell::install)
            if (settings.phoneControl && phoneControl == null) InfoCard(
                Icons.Rounded.TouchApp, "Phone control needs one more switch", "Turn on Chattifier in Android's Accessibility settings so the agent can see and tap the screen.",
                action = "Turn on" to { scope.launch { if (!ctx.app.phone.enableThroughAdb()) ctx.app.phone.openAccessibilitySettings() } },
            )
            if (!settings.onboardingDone) InfoCard(Icons.Rounded.Shield, "Keep working with the screen off", "Unlock background mode once so Android doesn't stop long tasks.", action = "Set up" to onOpenActivation)
        },
        onPickFolder = { pickFolder.launch(null) }, onEngine = { showEngine = true },
        onMode = { m -> update { it.copy(permissionMode = m) } },
        onNew = { agent.newSession(settings.codeFolder) }, onSessions = { showSessions = true }, onOpenSettings = onOpenSettings,
        onSend = agent::start, onNote = agent::sendNote, onStop = agent::stop, onDecide = agent::decide,
    )

    if (showEngine) {
        LaunchedEffect(settings.codeEngine, ocState) {
            if (settings.codeEngine == CodeEngine.OPENCODE && ocState == OpenCodeState.Installed && ocModels.isEmpty()) refreshModels()
        }
        EngineSheet(
            settings, EngineChoices(codeModels, codeModel?.id, ocState, ocModels, loadingModels, modelError, shell == ShellState.Ready),
            onEngine = { e -> update { it.copy(codeEngine = e) } }, onLocal = { id -> update { it.copy(codeModelId = id) } },
            onOpenCode = { id -> update { it.copy(openCodeModel = id) } },
            onInstall = openCode::install, onRefresh = { refreshModels() }, onDismiss = { showEngine = false },
        )
    }
    if (showSessions) {
        SessionSheet(
            sessions = sessions, currentId = state.sessionId, locked = state.running,
            onOpen = { id -> agent.openSession(id); showSessions = false },
            onDelete = { id -> agent.deleteSession(id) },
            onRename = { id, title -> agent.renameSession(id, title) },
            onDismiss = { showSessions = false },
        )
    }
}

/** The Code screen without its wiring, so it can be rendered in tests. */
@Composable
fun CodeContent(
    state: AgentState, settings: Settings, engineName: String, setup: @Composable () -> Unit,
    onPickFolder: () -> Unit, onEngine: () -> Unit, onMode: (PermissionMode) -> Unit, onNew: () -> Unit, onSessions: () -> Unit, onOpenSettings: () -> Unit,
    onSend: (String) -> Unit, onNote: (String) -> Unit, onStop: () -> Unit, onDecide: (Decision) -> Unit,
) {
    var task by rememberSaveable { mutableStateOf("") }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Code", style = MaterialTheme.typography.headlineMedium) },
                actions = {
                    if (!state.running && state.events.isNotEmpty()) IconButton(onClick = onNew) { Icon(Icons.Rounded.Add, "New session", Modifier.size(28.dp)) }
                    IconButton(onClick = onSessions) { Icon(Icons.Rounded.History, "Past sessions", Modifier.size(28.dp)) }
                    IconButton(onClick = onOpenSettings) { Icon(Icons.Rounded.Settings, "Code settings", Modifier.size(28.dp)) }
                },
            )
        },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            Setup(settings, engineName, state.running, onPickFolder, onEngine, onMode)
            AnimatedVisibility(state.plan.isNotEmpty()) { PlanCard(state.plan, state.running) }

            val list = rememberLazyListState()
            FollowEnd(list, state.events.size, (state.events.lastOrNull() as? AgentEvent.Reply)?.text?.length, state.approval, state.activity, enabled = state.events.isNotEmpty())
            Box(Modifier.weight(1f)) {
                LazyColumn(state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
                    if (!state.running) item(key = "setup") { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { setup() } }
                    if (state.events.isEmpty()) item(key = "empty") { EmptyState(onIdea = { task = it }) }
                    items(state.events, key = { it.id }, contentType = { it::class }) { e -> RiseIn { EventRow(e) } }
                    state.approval?.let { a -> item(key = "approval") { RiseIn { ApprovalCard(a, onDecide) } } }
                    if (state.running && state.approval == null) item(key = "busy") { Working(state) }
                }
                JumpToLatest(list)
            }

            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MessageField(task, { task = it }, if (state.running) "Add a note while it works" else "What should we build?", Modifier.weight(1f))
                if (state.running) {
                    AnimatedVisibility(task.isNotBlank()) { ActionButton(Icons.AutoMirrored.Rounded.Send, "Send note", { onNote(task.trim()); task = "" }) }
                    ActionButton(Icons.Rounded.Stop, "Stop", onStop, danger = true)
                } else {
                    ActionButton(Icons.Rounded.ArrowUpward, "Start", { if (settings.codeFolder == null) onPickFolder() else { onSend(task.trim()); task = "" } }, enabled = task.isNotBlank())
                }
            }
        }
    }
}

/** Where it works, who does the work, and how much it may do alone. */
@Composable
private fun Setup(settings: Settings, engineName: String, running: Boolean, onPick: () -> Unit, onEngine: () -> Unit, onMode: (PermissionMode) -> Unit) {
    var modes by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(onClick = onPick, enabled = !running, color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(Icons.Rounded.Folder, null, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(settings.codeFolder?.substringAfterLast('/') ?: "Choose a project folder", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        settings.codeFolder?.replace("/storage/emulated/0", "Phone storage")?.replace("/", " › ") ?: "The agent works on the files inside it",
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.StartEllipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!running) Icon(Icons.Rounded.SwapHoriz, "Change folder", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (settings.codeEngine == CodeEngine.OPENCODE) Icons.Rounded.Cloud else Icons.Rounded.Memory, engineName, !running, onEngine, Modifier.weight(1f, fill = false))
            Box {
                Pill(Icons.Rounded.Shield, settings.permissionMode.title, !running, { modes = true })
                DropdownMenu(modes, { modes = false }, shape = MaterialTheme.shapes.large) {
                    PermissionMode.entries.forEach { m ->
                        DropdownMenuItem(
                            text = { Column(Modifier.padding(vertical = 8.dp)) { Text(m.title, style = MaterialTheme.typography.bodyLarge); Text(m.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
                            trailingIcon = { if (m == settings.permissionMode) Icon(Icons.Rounded.Check, "Selected", tint = MaterialTheme.colorScheme.primary) },
                            onClick = { modes = false; onMode(m) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Pill(icon: ImageVector, text: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) =
    Surface(onClick = onClick, enabled = enabled, color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, shape = CircleShape, modifier = modifier) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(20.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
    }

@Composable
private fun PlanCard(plan: List<PlanStep>, running: Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    val done = plan.count { it.status == PlanStep.Status.DONE }
    val now = plan.firstOrNull { it.status == PlanStep.Status.DOING } ?: plan.firstOrNull { it.status == PlanStep.Status.TODO }
    val progress by animateFloatAsState(done.toFloat() / plan.size, MaterialTheme.motionScheme.slowSpatialSpec(), label = "plan")
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "arrow")
    Surface(onClick = { open = !open }, color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth()) {
        Column(Modifier.animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec()).padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("$done of ${plan.size} steps done", style = MaterialTheme.typography.labelMedium)
                    Text(now?.text ?: "Everything on the plan is done", style = MaterialTheme.typography.titleMedium, maxLines = if (open) 3 else 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Rounded.ExpandMore, if (open) "Hide the plan" else "Show the plan", Modifier.rotate(turn))
            }
            LinearWavyProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), amplitude = { if (running) 1f else 0f },
                color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = .2f),
            )
            if (open) Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                plan.forEach { step ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(
                            when (step.status) { PlanStep.Status.DONE -> Icons.Rounded.CheckCircle; PlanStep.Status.DOING -> Icons.Rounded.PlayCircle; PlanStep.Status.TODO -> Icons.Rounded.RadioButtonUnchecked },
                            when (step.status) { PlanStep.Status.DONE -> "Done"; PlanStep.Status.DOING -> "In progress"; PlanStep.Status.TODO -> "To do" }, Modifier.size(22.dp),
                        )
                        Text(step.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.alpha(if (step.status == PlanStep.Status.DONE) .7f else 1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun Working(state: AgentState) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val s = ((now - state.startedAt) / 1000).coerceAtLeast(0)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LoadingIndicator(Modifier.size(44.dp))
        AnimatedContent(state.activity ?: "Thinking", Modifier.weight(1f), transitionSpec = { (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { -it / 2 } + fadeOut()) }, label = "activity") {
            Text(it, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("%d:%02d".format(s / 60, s % 60), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EmptyState(onIdea: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("What should we build?", style = MaterialTheme.typography.headlineSmall)
        Text("It plans the job, writes the files and runs them, and keeps going with the screen off.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
        SuggestionRow(Icons.Rounded.Web, "Build a web page for…") { onIdea("Build a complete web page for ") }
        SuggestionRow(Icons.Rounded.BugReport, "Find and fix what's broken") { onIdea("Find out what's broken in this project and fix it") }
        SuggestionRow(Icons.Rounded.Lightbulb, "Explain this project") { onIdea("Explain what this project does and how it's organised") }
    }
}

@Composable
private fun SessionSheet(
    sessions: List<CodeSessionSummary>, currentId: String?, locked: Boolean,
    onOpen: (String) -> Unit, onDelete: (String) -> Unit, onRename: (String, String) -> Unit, onDismiss: () -> Unit,
) {
    var renaming by remember { mutableStateOf<CodeSessionSummary?>(null) }
    var deleting by remember { mutableStateOf<CodeSessionSummary?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text("Past sessions", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 24.dp, bottom = 12.dp))
        if (sessions.isEmpty()) Text("Nothing here yet. Your tasks are saved as you go.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(24.dp))
        if (locked) Text("Stop the current task to open another one.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 24.dp, bottom = 8.dp))
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sessions, key = { it.id }) { s ->
                Surface(
                    onClick = { onOpen(s.id) }, enabled = !locked,
                    color = if (s.id == currentId) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth().animateItem(),
                ) {
                    Row(Modifier.padding(start = 18.dp, end = 6.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(DateUtils.getRelativeTimeSpanString(s.updatedAt).toString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { renaming = s }) { Icon(Icons.Rounded.Edit, "Rename ${s.title}") }
                        IconButton(onClick = { deleting = s }, enabled = !(locked && s.id == currentId)) { Icon(Icons.Rounded.Delete, "Delete ${s.title}") }
                    }
                }
            }
        }
    }

    deleting?.let { s ->
        AlertDialog(
            onDismissRequest = { deleting = null }, title = { Text("Delete this session?") },
            text = { Text("“${s.title}” will be gone for good. The files it made stay in your project.") },
            confirmButton = { TextButton(onClick = { onDelete(s.id); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep") } },
        )
    }
    renaming?.let { s ->
        var name by remember(s.id) { mutableStateOf(s.title) }
        AlertDialog(
            onDismissRequest = { renaming = null }, title = { Text("Rename session") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }) },
            confirmButton = { TextButton(onClick = { onRename(s.id, name); renaming = null }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun InfoCard(icon: ImageVector, title: String, body: String, action: Pair<String, () -> Unit>) {
    Card(shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.padding(18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = action.second, modifier = Modifier.padding(top = 10.dp)) { Text(action.first) }
            }
        }
    }
}

@Composable
private fun ShellCard(state: ShellState, log: List<String>, onInstall: () -> Unit) {
    var showLogs by remember { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Terminal, null, tint = MaterialTheme.colorScheme.primary)
                Text("Built-in Linux shell", style = MaterialTheme.typography.titleMedium)
            }
            when (state) {
                ShellState.NotInstalled -> {
                    Text("A small Alpine Linux with bash, git, python, node and ripgrep, so the agent can run your project's commands. About 150 MB.", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = onInstall) { Text("Install") }
                }
                is ShellState.Installing -> {
                    if (state.progress != null) LinearWavyProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    Text(state.step, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { showLogs = !showLogs }) { Text(if (showLogs) "Hide logs" else "Show logs") }
                }
                is ShellState.Failed -> {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = RoundedCornerShape(12.dp)) {
                        Text(state.message, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = onInstall) { Text("Retry") }
                }
                else -> {}
            }
            AnimatedVisibility(showLogs || state is ShellState.Failed) { LogBox(log) }
        }
    }
}

@Composable
private fun EventRow(e: AgentEvent) {
    when (e) {
        is AgentEvent.Task -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary, shape = RoundedCornerShape(26.dp, 26.dp, 8.dp, 26.dp), modifier = Modifier.padding(start = 48.dp)) {
                Text(e.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp))
            }
        }
        is AgentEvent.Reply -> if (e.text.isNotBlank()) MarkdownText(e.text, foldCode = true)
        is AgentEvent.Note -> if (e.error) {
            Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { Icon(Icons.Rounded.Error, null); Text(e.text, style = MaterialTheme.typography.bodyMedium) }
            }
        } else Text(e.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        is AgentEvent.Tool -> ToolRow(e)
    }
}

private fun toolIcon(name: String) = when (name) {
    "read_file", "list_files", "read", "list", "glob" -> Icons.Rounded.Description
    "take_screenshot", "read_screen" -> Icons.Rounded.Visibility
    "search", "grep" -> Icons.Rounded.Search
    "write_file", "append_file", "edit_file", "write", "edit", "apply_patch" -> Icons.Rounded.Edit
    "web_search", "web_fetch", "websearch", "webfetch" -> Icons.Rounded.Public
    "open_app", "screen_tap", "screen_swipe", "screen_type", "screen_key" -> Icons.Rounded.TouchApp
    else -> Icons.Rounded.Terminal
}

@Composable
private fun ToolRow(t: AgentEvent.Tool) {
    val failed = t.status == AgentEvent.Tool.Status.Failed || t.status == AgentEvent.Tool.Status.Denied
    val busy = t.status == AgentEvent.Tool.Status.Running || t.status == AgentEvent.Tool.Status.Waiting
    var open by rememberSaveable { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    Surface(onClick = { open = !open }, enabled = t.output.isNotBlank(), color = c.surfaceContainerLow, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec()).padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = CircleShape, color = if (failed) c.errorContainer else c.secondaryContainer, contentColor = if (failed) c.onErrorContainer else c.onSecondaryContainer, modifier = Modifier.size(40.dp)) {
                    AnimatedContent(busy to failed, contentAlignment = Alignment.Center, label = "status") { (b, f) ->
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                            if (b) LoadingIndicator(Modifier.size(32.dp)) else Icon(if (f) (if (t.status == AgentEvent.Tool.Status.Denied) Icons.Rounded.Block else Icons.Rounded.Error) else toolIcon(t.name), if (f) t.status.name else null, Modifier.size(22.dp))
                        }
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(t.summary, style = MaterialTheme.typography.bodyMedium, maxLines = if (open) 8 else 2, overflow = TextOverflow.Ellipsis)
                    t.diff?.let { d ->
                        val (add, del) = d.split(' ').let { it[0] to it.getOrElse(1) { "" } }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(add, color = c.primary, style = MaterialTheme.typography.labelMedium)
                            if (del != "−0") Text(del, color = c.error, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                if (t.output.isNotBlank()) { val turn by animateFloatAsState(if (open) 180f else 0f, label = "arrow"); Icon(Icons.Rounded.ExpandMore, if (open) "Hide details" else "Show details", Modifier.rotate(turn), tint = c.onSurfaceVariant) }
            }
            if (t.attachments.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { items(t.attachments) { AttachmentThumb(it, size = 220) } }
            }
            // Failures show their last lines without a tap; everything else stays out of the way.
            if (open || failed && t.output.isNotBlank()) {
                Surface(color = c.surfaceContainerHighest, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    Text(
                        t.output.trimEnd().lines().takeLast(if (open) 400 else 6).joinToString("\n"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, softWrap = false,
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ApprovalCard(a: Approval, onDecide: (Decision) -> Unit) {
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(a.id) { haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer, shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(if (a.command != null) "Run this command?" else "${a.summary}?", style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, contentColor = MaterialTheme.colorScheme.onSurface, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Text(a.detail.take(4000), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()).padding(14.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { onDecide(Decision.DENY) }, Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Deny") }
                Button(onClick = { onDecide(Decision.ALLOW) }, Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Allow") }
            }
            TextButton(onClick = { onDecide(Decision.ALWAYS) }, Modifier.fillMaxWidth()) {
                Text(if (a.command != null) "Always allow “${a.command.trim().substringBefore(' ')}”" else "Allow all edits", maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onTertiaryContainer)
            }
        }
    }
}
