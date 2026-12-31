package com.ethan.localagent.engine

import android.content.Context
import com.ethan.localagent.data.ChatMessage
import com.ethan.localagent.data.ComputeBackend
import com.ethan.localagent.data.ModelEntry
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient

/** GGUF models through our own llama.cpp build (llama-server), CPU or Adreno GPU via OpenCL. */
class GgufModel private constructor(
    private val context: Context,
    private val http: OkHttpClient,
    private val model: ModelEntry,
    private val server: NativeServer,
) : LoadedModel {

    override fun open(systemPrompt: String, history: List<ChatMessage>, tools: List<ToolSpec>, temperature: Float): Session =
        OpenAiSession(context, http, server, systemPrompt, history, tools, temperature, acceptsImages = model.vision, acceptsAudio = model.audio)

    override val alive: Boolean get() = server.alive
    override fun close() = server.close()

    companion object {
        /** NVIDIA's looped model. "dory2" is a new architecture that the older llama.cpp refuses. */
        fun isDory(fileName: String) = fileName.contains("dory", ignoreCase = true)

        fun newArgs(model: String, projector: String?, contextTokens: Int, threads: Int, npu: Boolean, dory: Boolean): List<String> = buildList {
            add("-m"); add(model)
            projector?.let { add("--mmproj"); add(it); add("--no-mmproj-offload") }
            add("-c"); add(contextTokens.toString())
            add("-t"); add(threads.coerceAtMost(6).toString())
            if (npu) { add("--device"); add("HTP0"); add("-ngl"); add("99"); add("-b"); add("128") }
            else { add("--device"); add("none"); add("-ngl"); add("0") }
            // It runs its middle layers this many times per word. NVIDIA suggests two: most of the gain, half the cost of four.
            if (dory) { add("--override-kv"); add("dory2.num_loops=int:2") }
            add("--jinja"); add("-np"); add("1")
        }

        suspend fun load(context: Context, http: OkHttpClient, model: ModelEntry, backend: ComputeBackend, contextTokens: Int): GgufModel {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8).let { (it * 3 / 4).coerceAtLeast(2) }
            val args = buildList {
                add("-m"); add(model.path)
                model.projectorPath?.let { add("--mmproj"); add(it) }
                add("-c"); add(contextTokens.toString())
                add("-t"); add(threads.toString())
                add("-ngl"); add(if (backend == ComputeBackend.GPU) "99" else "0")
                if (backend == ComputeBackend.CPU) { add("--device"); add("none") }
                add("--jinja")
                add("--no-webui")
                add("-np"); add("1")
                add("--cache-reuse"); add("256")
            }
            // The NPU and newer kinds of model need the newer llama.cpp. Everything else stays on the
            // one that has the OpenCL (GPU) backend.
            val dory = isDory(model.fileName)
            if (dory && backend == ComputeBackend.GPU) error("This model can't use the GPU")
            val npu = backend == ComputeBackend.NPU
            val server = if (npu || dory) NativeServer(
                context, "libllama_rt_server.so", newArgs(model.path, model.projectorPath, contextTokens, threads, npu, dory), model.name,
                if (npu) mapOf("ADSP_LIBRARY_PATH" to context.applicationInfo.nativeLibraryDir, "LLAMA_GDN_SQUARE" to "1") else emptyMap(),
            ) else NativeServer(context, "libllama_server.so", args, model.name)
            try { server.start(http) } catch (e: Exception) { server.close(); throw e }
            return GgufModel(context, http, model, server)
        }
    }
}

/**
 * LFM2.5-Audio: true speech-to-speech. Hears audio, answers with text and its own synthesized
 * voice (24 kHz), streamed as it's generated. Runs Liquid AI's runner on the CPU.
 */
class SpeechModel private constructor(
    private val context: Context,
    private val http: OkHttpClient,
    private val server: NativeServer,
) : LoadedModel {

    override fun open(systemPrompt: String, history: List<ChatMessage>, tools: List<ToolSpec>, temperature: Float): Session =
        OpenAiSession(
            context, http, server,
            // The runner only accepts a fixed set of exact system prompts (it rejects anything else
            // with "Unsupported system prompt"). This one means "answer with text + speech". The
            // caller's prompt can't be used, so reply length is controlled by max_tokens instead.
            systemPrompt = "Respond with interleaved text and audio.",
            history = emptyList(), tools = emptyList(), temperature = temperature,
            acceptsImages = false, acceptsAudio = true,
            // Cap length so spoken replies stay short and conversational instead of rambling.
            extra = { first -> mapOf("reset_context" to JsonPrimitive(first), "max_tokens" to JsonPrimitive(384)) },
            incremental = true,
        )

    override val alive: Boolean get() = server.alive
    override fun close() = server.close()

    companion object {
        suspend fun load(context: Context, http: OkHttpClient, model: ModelEntry): SpeechModel {
            val args = listOf(
                "-m", model.path,
                "-mm", model.projectorPath ?: error("Missing the audio encoder file"),
                "-mv", model.vocoderPath ?: error("Missing the vocoder file"),
                "--tts-speaker-file", model.speakerPath ?: error("Missing the speaker tokenizer file"),
            )
            val server = NativeServer(context, "libliquid_audio_server.so", args, model.name)
            try { server.start(http) } catch (e: Exception) { server.close(); throw e }
            return SpeechModel(context, http, server)
        }
    }
}
