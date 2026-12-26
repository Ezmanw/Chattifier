package com.ethan.localagent.agent

import android.util.Log
import com.ethan.localagent.data.PermissionMode
import com.ethan.localagent.data.Settings
import com.ethan.localagent.shell.LinuxGuest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit

sealed interface OpenCodeState {
    data object NotInstalled : OpenCodeState
    data class Installing(val line: String) : OpenCodeState
    data object Installed : OpenCodeState
    data class Failed(val message: String) : OpenCodeState
}

data class OpenCodeModel(val id: String, val name: String, val free: Boolean, val context: Int, val images: Boolean)

/** What happens during an OpenCode run, already stripped of its wire format. */
sealed interface OpenCodeEvent {
    data object Connected : OpenCodeEvent
    data class Text(val id: String, val text: String, val done: Boolean) : OpenCodeEvent
    data class Tool(
        val id: String, val name: String, val status: AgentEvent.Tool.Status, val summary: String,
        val output: String, val diff: String?,
    ) : OpenCodeEvent
    data class Plan(val steps: List<PlanStep>) : OpenCodeEvent
    data class Permission(val id: String, val tool: String, val summary: String, val detail: String, val command: String?) : OpenCodeEvent
    data class Retrying(val message: String) : OpenCodeEvent
    data class Error(val message: String) : OpenCodeEvent
    data object Idle : OpenCodeEvent
}

/**
 * The real OpenCode (opencode.ai, MIT), installed into the built-in Linux shell and driven through
 * its own headless server. OpenCode's free models may only be used from OpenCode itself, so we run
 * it rather than calling its models directly. The server listens on this phone only, behind a
 * password made fresh each time.
 */
class OpenCode(http: OkHttpClient, private val shell: LinuxGuest, private val scope: CoroutineScope) {
    private val api = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
    /** A request that arrives while the server is still starting can go unanswered, so give up fast and ask again. */
    private val probe = http.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
    private val stream = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    private val _state = MutableStateFlow<OpenCodeState>(if (binary().exists()) OpenCodeState.Installed else OpenCodeState.NotInstalled)
    val state: StateFlow<OpenCodeState> = _state.asStateFlow()
    private val _models = MutableStateFlow<List<OpenCodeModel>>(emptyList())
    val models: StateFlow<List<OpenCodeModel>> = _models.asStateFlow()

    private val lock = Mutex()
    private var server: Server? = null

    private data class Server(val process: Process, val url: String, val auth: String, val key: String, val log: ArrayDeque<String>)

    private fun binary() = File(shell.rootfs, "usr/local/lib/node_modules/opencode-ai/package.json")

    fun install() {
        if (_state.value is OpenCodeState.Installing) return
        if (!shell.ready) { _state.value = OpenCodeState.Failed("Set up the Linux shell first."); return }
        _state.value = OpenCodeState.Installing("Downloading OpenCode…")
        scope.launch(Dispatchers.IO) {
            _state.value = try {
                val r = shell.run(INSTALL, "/root", 20 * 60_000L) { line -> if (line.isNotBlank()) _state.value = OpenCodeState.Installing(line.take(80)) }
                if (r.exitCode != 0) OpenCodeState.Failed("Couldn't install OpenCode.\n${r.output.trim().takeLast(400)}")
                else OpenCodeState.Installed
            } catch (e: Exception) {
                OpenCodeState.Failed(e.message ?: "Couldn't install OpenCode")
            }
        }
    }

    /** Asks OpenCode which models it can use right now. The free ones change often, so this is never hard-coded. */
    suspend fun refreshModels(folder: String, settings: Settings) {
        val s = ensureServer(folder, settings)
        _models.value = parseModels(call(s, "GET", "/config/providers"))
    }

    /**
     * Sends [task] and reports what happens until OpenCode is done. Pass the previous
     * [sessionId] to carry on the same conversation; [onSession] hands back the one in use.
     */
    suspend fun run(
        folder: String, settings: Settings, task: String, sessionId: String?,
        onSession: (String) -> Unit, onEvent: suspend (OpenCodeEvent, suspend (Decision) -> Unit) -> Unit,
    ) {
        val s = ensureServer(folder, settings)
        if (_models.value.isEmpty()) runCatching { _models.value = parseModels(call(s, "GET", "/config/providers")) }
        val model = pickModel(settings.openCodeModel, _models.value) ?: error("OpenCode has no models available right now. Check your internet connection.")
        val session = sessionId?.takeIf { runCatching { call(s, "GET", "/session/$it") }.isSuccess }
            ?: (call(s, "POST", "/session", buildJsonObject { put("title", task.take(60)) }).obj()["id"].text() ?: error("OpenCode didn't start a session"))
        onSession(session)
        current = s to session
        currentModel = model.id
        var finished = false
        try {
            val reader = EventReader(session)
            events(s).transformWhile { json ->
                var go = true
                for (e in reader.read(json)) { emit(e); if (e is OpenCodeEvent.Idle) go = false }
                go
            }.collect { e ->
                if (e is OpenCodeEvent.Connected) prompt(task)
                onEvent(e) { decision ->
                    val id = (e as? OpenCodeEvent.Permission)?.id ?: return@onEvent
                    val reply = when (decision) { Decision.ALLOW -> "once"; Decision.ALWAYS -> "always"; Decision.DENY -> "reject" }
                    call(s, "POST", "/permission/$id/reply", buildJsonObject { put("reply", reply) })
                }
                if (e is OpenCodeEvent.Idle) finished = true
            }
            if (!finished) error("OpenCode stopped unexpectedly.\n${synchronized(s.log) { s.log.takeLast(5).joinToString("\n") }}")
        } finally {
            current = null
            if (!finished) withContext(NonCancellable) { runCatching { call(s, "POST", "/session/$session/abort") } }
        }
    }

    @Volatile private var current: Pair<Server, String>? = null
    private var currentModel = ""

    /** Sends a message into the running session; OpenCode picks it up at its next step. */
    suspend fun prompt(text: String) {
        val (s, session) = current ?: return
        call(s, "POST", "/session/$session/prompt_async", buildJsonObject {
            putJsonObject("model") { put("providerID", currentModel.substringBefore('/')); put("modelID", currentModel.substringAfter('/')) }
            putJsonArray("parts") { addJsonObject { put("type", "text"); put("text", text) } }
        })
    }

    fun stopServer() { scope.launch { lock.withLock { server?.let { stop(it) }; server = null } } }

    private suspend fun ensureServer(folder: String, settings: Settings): Server = lock.withLock {
        check(shell.ready) { "OpenCode needs the built-in Linux shell. Set it up first." }
        check(binary().exists()) { "OpenCode isn't installed yet. Tap Install in the engine picker." }
        val config = config(settings.permissionMode, settings.allowedCommands, settings.webAccess)
        val key = "$folder\n$config"
        server?.let { if (it.process.isAlive && it.key == key) return@withLock it; stop(it); server = null }
        withContext(Dispatchers.IO) {
            val port = ServerSocket(0).use { it.localPort }
            val password = UUID.randomUUID().toString()
            val process = shell.spawn(
                "exec opencode serve --hostname 127.0.0.1 --port $port", folder,
                buildMap {
                    put("OPENCODE_SERVER_PASSWORD", password)
                    put("OPENCODE_CONFIG_CONTENT", config)
                    put("OPENCODE_DISABLE_AUTOUPDATE", "1")
                    if (settings.webAccess) put("OPENCODE_ENABLE_EXA", "1")
                },
            )
            val log = ArrayDeque<String>()
            Thread {
                runCatching { process.inputStream.bufferedReader().forEachLine { l -> synchronized(log) { log.addLast(l); while (log.size > 60) log.removeFirst() } } }
            }.apply { isDaemon = true }.start()
            val s = Server(process, "http://127.0.0.1:$port", Credentials.basic("opencode", password), key, log)
            try {
                val deadline = System.currentTimeMillis() + 60_000
                while (runCatching { call(s, "GET", "/global/health", client = probe) }.isFailure) {
                    val tail = synchronized(log) { log.takeLast(6).joinToString("\n") }
                    if (!process.isAlive) error("OpenCode couldn't start.\n$tail")
                    if (System.currentTimeMillis() > deadline) error("OpenCode took too long to start.\n$tail")
                    delay(300)
                }
            } catch (e: Throwable) { stop(s); throw e }
            Log.i(TAG, "opencode ready on $port")
            s.also { server = it }
        }
    }

    private fun stop(s: Server) {
        s.process.destroy()
        if (!s.process.waitFor(3, TimeUnit.SECONDS)) s.process.destroyForcibly()
    }

    private suspend fun call(s: Server, method: String, path: String, body: JsonObject? = null, client: OkHttpClient = api): JsonElement = withContext(Dispatchers.IO) {
        val payload = if (method == "GET") null else (body?.toString() ?: "{}").toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url(s.url + path).header("Authorization", s.auth).method(method, payload).build()
        runInterruptible {
            client.newCall(req).execute().use { r ->
                val text = r.body.string()
                if (!r.isSuccessful) error("OpenCode error ${r.code}: ${text.take(300)}")
                if (text.isBlank()) JsonObject(emptyMap()) else agentJson.parseToJsonElement(text)
            }
        }
    }

    private fun events(s: Server): Flow<JsonObject> = callbackFlow {
        val call = stream.newCall(Request.Builder().url("${s.url}/event").header("Authorization", s.auth).build())
        launch(Dispatchers.IO) {
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) error("OpenCode error ${r.code}")
                    val source = r.body.source()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        runCatching { agentJson.parseToJsonElement(line.removePrefix("data:").trim()).obj() }.getOrNull()?.let { trySendBlocking(it) }
                    }
                }
                close()
            } catch (e: Exception) { close(e) }
        }
        awaitClose { call.cancel() }
    }.buffer(kotlinx.coroutines.channels.Channel.UNLIMITED)

    companion object {
        private const val TAG = "OpenCode"
        // ripgrep and libstdc++ are what OpenCode's Alpine build links against or shells out to.
        private const val INSTALL = "apk add --no-progress libstdc++ libgcc ripgrep && npm install -g --prefix /usr/local --no-fund --no-audit --loglevel=http opencode-ai@1 && opencode --version"

        internal fun config(mode: PermissionMode, allowed: Set<String>, web: Boolean): String = buildJsonObject {
            put("autoupdate", false)
            put("share", "disabled")
            putJsonObject("permission") {
                put("edit", if (mode == PermissionMode.ASK) "ask" else "allow")
                if (mode == PermissionMode.ALWAYS) put("bash", "allow") else putJsonObject("bash") {
                    put("*", "ask") // the last matching rule wins, so this one goes first
                    allowed.sorted().forEach { put(it, "allow"); put("$it *", "allow") }
                }
                put("external_directory", if (mode == PermissionMode.ALWAYS) "allow" else "ask")
                put("webfetch", if (web) "allow" else "deny")
                put("websearch", if (web) "allow" else "deny")
                put("question", "deny") // it asks in its reply instead, which our chat can show
            }
        }.toString()

        internal fun parseModels(json: JsonElement): List<OpenCodeModel> = (json.obj()["providers"] as? JsonArray).orEmpty().flatMap { p ->
            val provider = p.obj()["id"].text() ?: return@flatMap emptyList()
            (p.obj()["models"] as? JsonObject).orEmpty().values.mapNotNull { m ->
                val o = m.obj()
                val caps = o["capabilities"].obj()
                if (caps["toolcall"].text() != "true" || o["status"].text() == "deprecated") return@mapNotNull null
                val cost = o["cost"].obj()
                OpenCodeModel(
                    id = "$provider/${o["id"].text() ?: return@mapNotNull null}",
                    name = o["name"].text().orEmpty().removeSuffix(" Free"),
                    free = provider == "opencode" && cost["input"].num() == 0.0 && cost["output"].num() == 0.0,
                    context = (o["limit"].obj()["context"] as? JsonPrimitive)?.intOrNull ?: 0,
                    images = caps["input"].obj()["image"].text() == "true",
                )
            }
        }.sortedWith(compareByDescending<OpenCodeModel> { it.free }.thenBy { it.name })

        internal fun pickModel(wanted: String?, models: List<OpenCodeModel>): OpenCodeModel? =
            models.firstOrNull { it.id == wanted } ?: models.firstOrNull { it.id == "opencode/big-pickle" } ?: models.firstOrNull { it.free }
    }
}

/** Turns OpenCode's event stream into [OpenCodeEvent]s for one session. */
internal class EventReader(private val session: String) {
    private val userMessages = mutableSetOf<String>()
    private val texts = mutableMapOf<String, String>()
    private var started = false

    fun read(e: JsonObject): List<OpenCodeEvent> {
        val p = e["properties"].obj()
        val mine = p["sessionID"].text() == session
        return when (e["type"].text()) {
            "server.connected" -> listOf(OpenCodeEvent.Connected)
            "message.updated" -> {
                val info = p["info"].obj()
                if (info["role"].text() == "user") info["id"].text()?.let { userMessages += it }
                emptyList()
            }
            "message.part.updated" -> if (mine) part(p["part"].obj()) else emptyList()
            "message.part.delta" -> {
                val id = p["partID"].text()
                // Reasoning streams through here too; only parts already announced as text are shown.
                if (!mine || id !in texts || p["field"].text() != "text") emptyList()
                else {
                    val now = texts.getValue(id!!) + p["delta"].text().orEmpty()
                    texts[id] = now
                    listOf(OpenCodeEvent.Text(id, now, done = false))
                }
            }
            "todo.updated" -> if (mine) listOf(OpenCodeEvent.Plan(todos(p["todos"]))) else emptyList()
            // Helpers OpenCode starts have their own session, but their requests still need an answer.
            "permission.asked" -> listOf(permission(p))
            "session.status" -> {
                val st = p["status"].obj()
                when {
                    !mine -> emptyList()
                    st["type"].text() == "busy" -> { started = true; emptyList() }
                    st["type"].text() == "retry" -> listOf(OpenCodeEvent.Retrying(st["message"].text() ?: "Trying again"))
                    else -> emptyList()
                }
            }
            "session.error" -> if (mine || p["sessionID"] == null) {
                val err = p["error"].obj()
                if (err["name"].text() == "MessageAbortedError") emptyList()
                else listOf(OpenCodeEvent.Error(err["data"].obj()["message"].text() ?: err["name"].text() ?: "OpenCode hit an error"))
            } else emptyList()
            "session.idle" -> if (mine && started) listOf(OpenCodeEvent.Idle) else emptyList()
            else -> emptyList()
        }
    }

    private fun part(part: JsonObject): List<OpenCodeEvent> {
        val id = part["id"].text() ?: return emptyList()
        if (part["messageID"].text() in userMessages) return emptyList()
        return when (part["type"].text()) {
            "text" -> {
                val t = part["text"].text().orEmpty()
                texts[id] = t
                listOf(OpenCodeEvent.Text(id, t, done = part["time"].obj()["end"] != null))
            }
            "tool" -> tool(id, part)
            else -> emptyList()
        }
    }

    private fun tool(id: String, part: JsonObject): List<OpenCodeEvent> {
        val name = part["tool"].text().orEmpty()
        val st = part["state"].obj()
        val status = when (st["status"].text()) {
            "completed" -> AgentEvent.Tool.Status.Done
            "error" -> AgentEvent.Tool.Status.Failed
            "running" -> AgentEvent.Tool.Status.Running
            else -> return emptyList() // still being written; there's nothing to describe yet
        }
        if (name.startsWith("todo")) return emptyList() // shown as the plan
        val input = st["input"].obj()
        val output = st["output"].text() ?: st["error"].text() ?: st["metadata"].obj()["output"].text().orEmpty()
        return listOf(OpenCodeEvent.Tool(id, name, status, summary(name, input, st["title"].text()), output.take(6_000), diff(name, input)))
    }

    private fun summary(name: String, i: JsonObject, title: String?): String {
        val file = i["filePath"].text()?.substringAfterLast('/')
        return when (name) {
            "read" -> "Read $file"
            "write" -> "Wrote $file"
            "edit" -> "Edited $file"
            "bash" -> "Ran ${i["command"].text()}"
            "grep" -> "Searched for ${i["pattern"].text()}"
            "glob", "list" -> "Looked for ${i["pattern"].text() ?: "files"}"
            "webfetch" -> "Opened ${i["url"].text()}"
            "websearch" -> "Searched the web for ${i["query"].text()}"
            "task" -> "Helper: ${i["description"].text()}"
            else -> title?.ifBlank { null } ?: name.replace('_', ' ')
        }
    }

    private fun diff(name: String, i: JsonObject): String? {
        fun lines(k: String) = i[k].text()?.trimEnd('\n')?.let { if (it.isEmpty()) 0 else it.lines().size } ?: 0
        return when (name) { "write" -> "+${lines("content")} −0"; "edit" -> "+${lines("newString")} −${lines("oldString")}"; else -> null }
    }

    private fun permission(p: JsonObject): OpenCodeEvent {
        val kind = p["permission"].text().orEmpty()
        val meta = p["metadata"].obj()
        val command = meta["command"].text()
        val patterns = (p["patterns"] as? JsonArray).orEmpty().mapNotNull { it.text() }
        val summary = when {
            command != null -> "Run $command"
            kind == "edit" -> "Edit ${meta["filepath"].text()?.substringAfterLast('/') ?: patterns.firstOrNull()}"
            kind == "external_directory" -> "Use a folder outside the project"
            else -> kind.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
        // The diff header repeats the path three times; only the changed lines matter here.
        val diff = meta["diff"].text()?.lines()?.dropWhile { !it.startsWith("@@") }?.joinToString("\n")
        return OpenCodeEvent.Permission(p["id"].text().orEmpty(), kind, summary, command ?: diff?.ifBlank { null } ?: patterns.joinToString("\n"), command)
    }

    private fun todos(e: JsonElement?): List<PlanStep> = (e as? JsonArray).orEmpty().mapNotNull { t ->
        val o = t.obj()
        PlanStep(o["content"].text() ?: return@mapNotNull null, when (o["status"].text()) {
            "completed", "cancelled" -> PlanStep.Status.DONE; "in_progress" -> PlanStep.Status.DOING; else -> PlanStep.Status.TODO
        })
    }
}

private fun JsonElement?.obj(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.doubleOrNull
