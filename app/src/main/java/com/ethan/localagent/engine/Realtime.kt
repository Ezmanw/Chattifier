package com.ethan.localagent.engine

import android.content.Context
import android.os.Build
import android.util.Base64
import com.ethan.localagent.data.AttachmentKind
import com.ethan.localagent.data.ChatMessage
import com.ethan.localagent.data.ComputeBackend
import com.ethan.localagent.data.ModelEntry
import com.ethan.localagent.util.Media
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.concurrent.TimeUnit

/** Qualcomm chips whose NPU our llama.cpp build has a Hexagon library for. */
object Hexagon {
    fun arch(soc: String = Build.SOC_MODEL): String? = when (soc.uppercase()) {
        "SM8550" -> "v73"; "SM8650" -> "v75"; "SM8750" -> "v79"; "SM8850" -> "v81"; else -> null
    }
}

/**
 * LFM3-Audio: one model that hears speech and answers in its own voice. Runs in a newer llama.cpp
 * than ordinary GGUF models use. On a supported Snapdragon the language model, by far the biggest
 * part, runs on the NPU while the audio encoder and the voice stay on the CPU.
 */
class RealtimeModel private constructor(private val http: OkHttpClient, private val server: NativeServer, private val voice: suspend () -> String) : LoadedModel {
    override val alive: Boolean get() = server.alive

    override fun open(systemPrompt: String, history: List<ChatMessage>, tools: List<ToolSpec>, temperature: Float): Session =
        RealtimeSession(http, server.baseUrl, { server.alive }, { server.tail(4) }, systemPrompt, voice)

    override fun close() = server.close()

    companion object {
        fun args(model: String, projector: String, backend: ComputeBackend, contextTokens: Int, cores: Int): List<String> = buildList {
            add("-m"); add(model)
            add("--mmproj"); add(projector)
            add("--no-mmproj-offload")
            // Two slots: the conversation, and the one that reads replies out in the male voice.
            add("-c"); add((contextTokens * 3 / 2).toString())
            add("-t"); add((cores * 3 / 4).coerceIn(2, 6).toString())
            add("-np"); add("2")
            add("--jinja")
            add("--reasoning"); add("off")
            if (backend == ComputeBackend.NPU) { add("--device"); add("HTP0"); add("-ngl"); add("99"); add("-fa"); add("on"); add("-b"); add("128") }
            else { add("--device"); add("none"); add("-ngl"); add("0") }
        }

        suspend fun load(context: Context, http: OkHttpClient, model: ModelEntry, backend: ComputeBackend, contextTokens: Int, voice: suspend () -> String): RealtimeModel {
            val args = args(model.path, model.projectorPath ?: error("Missing the audio file that comes with this model"), backend, contextTokens, Runtime.getRuntime().availableProcessors())
            val env = if (backend == ComputeBackend.NPU) mapOf("ADSP_LIBRARY_PATH" to context.applicationInfo.nativeLibraryDir) else emptyMap()
            val server = NativeServer(context, "libllama_rt_server.so", args, model.name, env)
            try { server.start(http) } catch (e: Exception) { server.close(); throw e }
            return RealtimeModel(http, server, voice)
        }
    }
}

/** A spoken conversation over llama.cpp's `/v1/realtime` WebSocket. The server remembers earlier turns. */
class RealtimeSession(
    http: OkHttpClient,
    private val baseUrl: String,
    private val serverAlive: () -> Boolean,
    private val serverLog: () -> String,
    private val instructions: String,
    /** Asked once, when the conversation starts: the server can't change voice after that. */
    private val voice: suspend () -> String = { "" },
) : Session {
    private val client = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val events = Channel<JsonObject>(Channel.UNLIMITED)
    private var socket: WebSocket? = null
    @Volatile private var closed = false
    /** A reply that was interrupted still has events on the way; they mustn't leak into the next one. */
    @Volatile private var replying = false
    private var outputRate = 24_000
    /**
     * In a live conversation LFM3 ignores the voice it was asked for and answers as a woman. It does
     * obey in its read-aloud mode, so for the male voice it answers in text and then speaks each
     * sentence that way.
     */
    private var readAloud: String? = null

    override val alive: Boolean get() = !closed && serverAlive()

    override fun send(turn: Turn): Flow<ReplyChunk> = channelFlow {
        connect()
        if (replying) {
            post("response.cancel")
            withTimeoutOrNull(10_000) { awaitEvent("response.done") } ?: throw fail("The last reply didn't stop")
            replying = false
        }
        val user = turn as? Turn.User ?: error("This model only takes speech and text")
        for (a in user.attachments) if (a.kind == AttachmentKind.AUDIO) {
            // 16-bit mono at 16 kHz, straight from our own recorder.
            Media.wavPcm(File(a.path)).asIterable().chunked(CHUNK).forEach { part ->
                post("input_audio_buffer.append") { put("audio", Base64.encodeToString(part.toByteArray(), Base64.NO_WRAP)) }
            }
            post("input_audio_buffer.commit")
        }
        if (user.text.isNotBlank()) post("conversation.item.create") {
            putJsonObject("item") {
                put("type", "message"); put("role", "user")
                putJsonArray("content") { addJsonObject { put("type", "input_text"); put("text", user.text) } }
            }
        }
        replying = true
        post("response.create")
        val aloud = readAloud
        val sentences = Channel<String>(Channel.UNLIMITED)
        if (aloud != null) launch { for (s in sentences) speak(s, aloud) { send(ReplyChunk(audio = it, audioSampleRate = outputRate)) } }
        val pending = StringBuilder()
        while (true) {
            val e = next()
            when (e.type()) {
                "response.output_text.delta" -> {
                    send(ReplyChunk(text = e.text("delta")))
                    if (aloud != null) { pending.append(e.text("delta")); while (true) sentences.send(takeSentence(pending) ?: break) }
                }
                "response.output_audio.delta" -> send(ReplyChunk(audio = pcm16(Base64.decode(e.text("delta"), Base64.DEFAULT)), audioSampleRate = outputRate))
                "response.done" -> { replying = false; break }
            }
        }
        if (pending.isNotBlank()) sentences.send(pending.toString().trim())
        sentences.close()
    }.flowOn(Dispatchers.IO)

    private suspend fun speak(text: String, voice: String, onAudio: suspend (FloatArray) -> Unit) = coroutineScope {
        val body = buildJsonObject { put("input", text); put("voice", voice); put("stream", true); put("response_format", "pcm16") }
        val call = client.newCall(Request.Builder().url("$baseUrl/tts").post(body.toString().toRequestBody("application/json".toMediaType())).build())
        // Being interrupted has to stop the voice now, not at the end of the sentence.
        val stop = launch { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw fail(r.body.string().take(200))
                val source = r.body.source()
                while (!source.exhausted()) {
                    source.request(9_600) // 0.2 s
                    onAudio(pcm16(source.readByteArray(minOf(source.buffer.size, 9_600L) / 2 * 2)))
                    if (source.buffer.size == 1L) break
                }
            }
        } finally { stop.cancel() }
    }

    private suspend fun connect() {
        if (socket != null) return
        val req = Request.Builder().url("$baseUrl/v1/realtime").build()
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()?.let { events.trySend(it) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { finish(reason.ifBlank { "The voice model hung up" }) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { finish(t.message ?: "The voice model stopped") }
        })
        awaitEvent("session.created")
        readAloud = voice().takeIf { it == "male" }
        post("session.update") {
            putJsonObject("session") {
                put("instructions", if (readAloud == null) "$VOICE_CHAT $instructions".trim() else instructions)
                putJsonArray("output_modalities") { add("text"); if (readAloud == null) add("audio") }
                putJsonObject("audio") { putJsonObject("input") { putJsonObject("format") { put("type", "audio/pcm"); put("rate", Media.SAMPLE_RATE) } } }
            }
        }
        val session = awaitEvent("session.updated")["session"] as? JsonObject
        ((((session?.get("audio") as? JsonObject)?.get("output") as? JsonObject)?.get("format") as? JsonObject)?.get("rate") as? JsonPrimitive)?.intOrNull?.let { outputRate = it }
    }

    private fun finish(why: String) { closed = true; events.close(IllegalStateException(why)) }

    private suspend fun next(): JsonObject {
        val e = try { events.receive() } catch (e: CancellationException) { throw e } catch (e: Exception) { throw fail(e.message) }
        if (e.type() == "error") { close(); throw fail((e["error"] as? JsonObject)?.text("message")) }
        return e
    }

    private suspend fun awaitEvent(type: String): JsonObject { while (true) next().let { if (it.type() == type) return it } }

    private fun fail(why: String?) = IllegalStateException("The voice model stopped: ${why ?: "unknown reason"}" + if (serverAlive()) "" else "\n${serverLog()}")

    private fun post(type: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        socket?.send(buildJsonObject { put("type", type); fields() }.toString())
    }

    override fun cancel() { if (replying) post("response.cancel") }

    override fun close() { closed = true; socket?.cancel(); socket = null }

    private fun JsonObject.type() = text("type")
    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()

    companion object {
        /** The instruction LFM3 was trained with. Without it, it sometimes just repeats what you said. */
        private const val VOICE_CHAT = "Respond with interleaved text and audio."
        private const val CHUNK = 32_000 // one second

        /** Takes the first finished sentence. Very short ones wait for the next: on their own, the voice is unreliable. */
        internal fun takeSentence(b: StringBuilder): String? {
            var i = 0
            while (i < b.length - 1) {
                if (b[i] in ".!?\n" && b[i + 1].isWhitespace() && i >= 24) { val s = b.substring(0, i + 1).trim(); b.delete(0, i + 2); return s }
                i++
            }
            return null
        }

        internal fun pcm16(b: ByteArray) = FloatArray(b.size / 2) { i -> ((b[i * 2].toInt() and 0xff) or (b[i * 2 + 1].toInt() shl 8)) / 32768f }
    }
}
