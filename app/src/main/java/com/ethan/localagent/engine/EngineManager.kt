package com.ethan.localagent.engine

import android.content.Context
import android.util.Log
import com.ethan.localagent.data.ChatMessage
import com.ethan.localagent.data.ComputeBackend
import com.ethan.localagent.data.EngineKind
import com.ethan.localagent.data.ModelEntry
import com.ethan.localagent.data.ModelRepository
import com.ethan.localagent.data.Prefs
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LogSeverity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

sealed interface EngineState {
    data object Idle : EngineState
    data class Loading(val model: ModelEntry, val backend: ComputeBackend) : EngineState
    data class Ready(val model: ModelEntry, val backend: ComputeBackend, val note: String? = null) : EngineState
    data class Failed(val model: ModelEntry?, val message: String) : EngineState
}

/** The part of the engine a conversation needs: take the one live session, and tell if it's still yours. */
interface SessionSource {
    /** Context size of the loaded model, in tokens. */
    val contextTokens: Int
    suspend fun sessionFor(
        owner: Any,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec> = emptyList(),
        forceNew: Boolean = false,
        modelId: String? = null,
        minContext: Int = 0,
    ): Session
    fun owns(owner: Any): Boolean
    suspend fun resetSession(owner: Any)
    fun cancel()
}

/**
 * Owns the single loaded model, whichever runtime it needs (LiteRT-LM, llama.cpp, or the
 * speech-to-speech runner). Chat, voice mode and the coding agent share it and take turns
 * holding the one live session; whoever loses the slot gets re-seeded from its own history.
 */
class EngineManager(
    private val context: Context,
    private val prefs: Prefs,
    private val models: ModelRepository,
    private val http: OkHttpClient,
    @Suppress("unused") private val scope: CoroutineScope,
) : SessionSource {
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var loadedModel: LoadedModel? = null
    private var loadedKey: Pair<String, ComputeBackend>? = null
    /** Context asked for, and what the model actually got if that much didn't fit in memory. */
    private var askedContext = 0
    override var contextTokens = 0
        private set
    private val npuCrashed = mutableSetOf<String>()
    private var session: Session? = null
    private var sessionOwner: Any? = null

    init {
        runCatching { Engine.setNativeMinLogSeverity(LogSeverity.ERROR) }
        ExperimentalFlags.enableBenchmark = true
    }

    val current: ModelEntry? get() = (state.value as? EngineState.Ready)?.model

    suspend fun ensureLoaded(model: ModelEntry? = null): EngineState.Ready = mutex.withLock { ensureLoadedLocked(model) }

    private suspend fun ensureLoadedLocked(modelArg: ModelEntry?, minContext: Int = 0): EngineState.Ready {
        val settings = prefs.current()
        val model = modelArg ?: models.byId(settings.activeModelId) ?: models.models.value.firstOrNull()
            ?: throw IllegalStateException("No model installed yet. Get one from the Models tab.")
        val wanted = settings.backend
        val chosen = when {
            model.npuOnly -> minOf(settings.contextTokens, model.npuContext)
            // Plenty for a spoken chat, and it leaves room in the NPU's 3.5 GB window.
            model.kind == EngineKind.REALTIME -> minOf(settings.contextTokens, 8_192)
            else -> settings.contextTokens
        }
        val context0 = if (model.npuOnly) chosen else maxOf(settings.contextTokens, minContext)
        val key = model.id to wanted
        val st = state.value
        val dead = loadedModel?.alive == false
        // A crash on the NPU would only happen again, so give this model the CPU until the app restarts.
        if (dead && model.kind != EngineKind.LITERT && (st as? EngineState.Ready)?.backend == ComputeBackend.NPU) npuCrashed += model.id
        if (!dead && loadedModel != null && loadedKey == key && askedContext >= context0 && st is EngineState.Ready) return st

        val switching = loadedModel != null
        closeLocked()
        // Drivers hand memory back a moment after the old model is gone; NPU loads fail without it.
        if (switching && model.npuOnly) delay(1_500)
        val errors = mutableListOf<String>()
        for ((backend, tokens) in fallbackChain(model, wanted).flatMap { b -> listOf(context0, chosen, 4_096).filter { it <= context0 }.distinct().map { b to it } }) {
            _state.value = EngineState.Loading(model, backend)
            try {
                // Once started, a load always finishes: abandoning it halfway would leak the model and
                // look like a failure, just because the screen that asked for it was closed.
                loadedModel = withContext(Dispatchers.IO + NonCancellable) {
                    when (model.kind) {
                        EngineKind.LITERT -> LiteRtModel.load(context, model, backend, tokens)
                        EngineKind.GGUF -> GgufModel.load(context, http, model, backend, tokens)
                        EngineKind.REALTIME -> RealtimeModel.load(context, http, model, backend, tokens) { prefs.current().modelVoice }
                        EngineKind.SPEECH -> SpeechModel.load(context, http, model)
                    }
                }
                loadedKey = key
                askedContext = context0
                contextTokens = tokens
                val note = when {
                    backend == wanted || model.npuOnly -> null
                    model.id in npuCrashed -> "The NPU stopped working with this model, so it's running on ${backend.label}"
                    errors.isNotEmpty() && model.kind != EngineKind.LITERT && wanted == ComputeBackend.NPU || errors.isNotEmpty() && model.kind == EngineKind.REALTIME -> "Running on ${backend.label}. The NPU said: ${errors.first().take(160)}"
                    model.kind == EngineKind.LITERT -> "${wanted.label} isn't available for this model, so it's running on ${backend.label}"
                    else -> "This model runs on ${backend.label}"
                }
                return EngineState.Ready(model, backend, note).also { _state.value = it }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) {
                    if (loadedModel == null) _state.value = EngineState.Idle
                    throw t
                }
                Log.w(TAG, "Loading ${model.name} on $backend failed", t)
                errors += "${backend.label}: " + if (model.kind == EngineKind.LITERT) LoadErrors.explain(t, model) else t.message?.lineSequence()?.filter { it.isNotBlank() }?.toList()?.takeLast(if (backend == ComputeBackend.NPU) 4 else 1)?.joinToString("\n") ?: "$t"
            }
        }
        val msg = "Couldn't load ${model.name}.\n" + errors.joinToString("\n")
        _state.value = EngineState.Failed(model, msg)
        throw IllegalStateException(msg)
    }

    private fun fallbackChain(model: ModelEntry, wanted: ComputeBackend): List<ComputeBackend> {
        if (model.npuOnly) return listOf(ComputeBackend.NPU)
        val first = model.effectiveBackend(wanted)
        return listOf(first, ComputeBackend.GPU, ComputeBackend.CPU).distinct().filter { model.supports(it) && !(it == ComputeBackend.NPU && model.id in npuCrashed) }
            .ifEmpty { listOf(ComputeBackend.CPU) }
    }

    /**
     * A live session for [owner]. If someone else held the slot (or [forceNew]), a fresh one is
     * opened and seeded with [history] so the owner picks up where it left off.
     */
    override suspend fun sessionFor(
        owner: Any,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec>,
        forceNew: Boolean,
        modelId: String?,
        minContext: Int,
    ): Session = mutex.withLock {
        val ready = ensureLoadedLocked(modelId?.let { models.byId(it) }, minContext)
        val existing = session
        if (!forceNew && existing != null && sessionOwner === owner && existing.alive) return@withLock existing
        existing?.runCatching { close() }
        val s = withContext(Dispatchers.IO) {
            loadedModel!!.open(systemPrompt, history, tools, prefs.current().temperature)
        }
        Log.i(TAG, "session for ${owner::class.simpleName} on ${ready.backend}")
        session = s
        sessionOwner = owner
        s
    }

    override fun owns(owner: Any): Boolean = sessionOwner === owner && session?.alive == true

    override suspend fun resetSession(owner: Any) = mutex.withLock {
        if (sessionOwner === owner) {
            session?.runCatching { close() }
            session = null
            sessionOwner = null
        }
    }

    override fun cancel() { session?.cancel() }

    fun stats(): Pair<Float?, ComputeBackend?> = session?.tokensPerSecond() to (state.value as? EngineState.Ready)?.backend

    suspend fun unload() = mutex.withLock { closeLocked(); _state.value = EngineState.Idle }

    private fun closeLocked() {
        session?.runCatching { close() }
        session = null
        sessionOwner = null
        loadedModel?.runCatching { close() }
        loadedModel = null
        loadedKey = null
    }

    companion object {
        private const val TAG = "EngineManager"
    }
}
