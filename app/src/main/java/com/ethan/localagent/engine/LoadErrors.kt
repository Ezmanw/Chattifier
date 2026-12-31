package com.ethan.localagent.engine

import android.os.Process
import com.ethan.localagent.data.ModelEntry
import java.util.concurrent.TimeUnit

/** Turns LiteRT's one-line failures into something that says what went wrong and what to do. */
internal object LoadErrors {
    private val INTERESTING = Regex("qnn|litert|fastrpc|adsprpc|cdsp|tflite|htp", RegexOption.IGNORE_CASE)

    fun explain(t: Throwable, model: ModelEntry): String {
        val message = t.message.orEmpty().lines().map { it.trim(' ', '└', '├', '─', '│') }.filter { it.isNotBlank() }.takeLast(4).joinToString("\n").ifBlank { "$t" }
        val advice = if (model.npuOnly && "invocation context" in message)
            "The phone's NPU refused this file. It was probably built for a different NPU software version. Try the Gemma 4 E2B · NPU download in the Models tab, or a CPU/GPU model."
        else null
        val log = if (model.npuOnly) nativeLog() else ""
        return listOfNotNull(message, advice, log.ifBlank { null }?.let { "Details:\n$it" }).joinToString("\n\n")
    }

    /** The driver explains itself only in the system log. An app may read its own lines. */
    private fun nativeLog(): String = runCatching {
        val p = ProcessBuilder("logcat", "-d", "-v", "brief", "-t", "400", "--pid=${Process.myPid()}", "*:W").redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(2, TimeUnit.SECONDS)
        pick(text)
    }.getOrDefault("")

    fun pick(log: String): String = log.lines().filter { INTERESTING.containsMatchIn(it) && !it.contains("EngineManager") }
        .map { it.substringAfter("): ", it).trim().take(220) }.distinct().takeLast(8).joinToString("\n")
}
