package com.ethan.localagent.agent

import com.ethan.localagent.engine.ToolCallRequest
import java.util.UUID

/**
 * A model reply split into what the user should read and what the model wanted to do.
 * [cut] is a call that never finished (the reply hit its length limit or lost its closing tag);
 * its arguments hold whatever arrived, and [cutKey] names the argument that was being written.
 */
data class ParsedReply(
    val text: String,
    val calls: List<ToolCallRequest> = emptyList(),
    val cut: ToolCallRequest? = null,
    val cutKey: String? = null,
)

/**
 * Finds tool calls that a model wrote out as text. The runtime normally turns these into real
 * calls, but when one is malformed or cut short it hands us the raw markup instead, and showing
 * that to the user means dumping a source file into the chat. Understands Gemma
 * (`<|tool_call>call:name{key:<|"|>text<|"|>}<tool_call|>`), Hermes/Qwen (`<tool_call>{json}`)
 * and our own ```` ```tool ```` fallback.
 */
object ToolCallText {
    private val OPENERS = listOf("<|tool_call>", "<tool_call>", "```tool")
    private val CLOSERS = listOf("<tool_call|>", "</tool_call>", "```")
    private val BARE = Regex("(?m)^\\s*call:(\\w+)\\{")
    private val LEFTOVERS = Regex("<tool_call\\|>|</tool_call>|<\\|tool_response>|<tool_response\\|>|<end_of_turn>|<turn\\|>")

    /** The part of a still-streaming reply that is safe to show. */
    fun visible(text: String): String {
        var end = OPENERS.map { text.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: text.length
        BARE.find(text)?.let { end = minOf(end, it.range.first) }
        var shown = text.substring(0, end)
        // Don't flash the first characters of a marker while the rest is still on its way.
        if (end == text.length) {
            val partial = OPENERS.maxOf { m -> (minOf(m.length - 1, shown.length) downTo 1).firstOrNull { shown.endsWith(m.take(it)) } ?: 0 }
            shown = shown.dropLast(partial)
        }
        return LEFTOVERS.replace(shown, "").trim()
    }

    fun parse(text: String, known: Set<String>): ParsedReply {
        val shown = StringBuilder()
        val calls = mutableListOf<ToolCallRequest>()
        var at = 0
        while (at < text.length) {
            val opener = OPENERS.mapNotNull { m -> text.indexOf(m, at).takeIf { it >= 0 }?.let { it to m } }.minByOrNull { it.first }
            val bare = BARE.find(text, at)?.takeIf { it.groupValues[1] in known }
            if (opener == null && bare == null) break
            val useBare = bare != null && (opener == null || bare.range.first < opener.first)
            val start = if (useBare) bare!!.range.first else opener!!.first
            var i = if (useBare) start else start + opener!!.second.length
            if (!useBare && opener!!.second == "```tool") {
                val label = text.substring(i).takeWhile { it.isLetterOrDigit() || it == '_' }
                if (label !in setOf("", "_call", "_code")) { // e.g. ```toolchain, an ordinary code block
                    shown.append(text, at, i); at = i; continue
                }
                i += label.length
            }
            shown.append(text, at, start)
            while (i < text.length && text[i].isWhitespace()) i++

            var name: String? = null
            if (text.startsWith("call:", i)) {
                val brace = text.indexOf('{', i)
                name = (if (brace < 0) text.substring(i + 5) else text.substring(i + 5, brace)).trim()
                i = if (brace < 0) text.length else brace
            }
            if (i >= text.length || text[i] != '{') {
                return ParsedReply(clean(shown), calls, request(name.orEmpty(), emptyMap()))
            }
            val reader = ArgReader(text, i)
            var args = reader.obj()
            if (name == null) {
                name = args["name"]?.toString().orEmpty()
                @Suppress("UNCHECKED_CAST")
                args = (args["arguments"] ?: args["parameters"]) as? Map<String, Any?> ?: emptyMap()
            }
            if (reader.cut) return ParsedReply(clean(shown), calls, request(name, args), reader.cutKey)
            calls += request(name, args)
            i = reader.i
            while (i < text.length && text[i].isWhitespace()) i++
            CLOSERS.firstOrNull { text.startsWith(it, i) }?.let { i += it.length }
            at = i
        }
        if (at < text.length) shown.append(text, at, text.length)
        return ParsedReply(clean(shown), calls)
    }

    private fun clean(s: CharSequence) = LEFTOVERS.replace(s, "").trim()
    private fun request(name: String, args: Map<String, Any?>) = ToolCallRequest(UUID.randomUUID().toString(), name, args)
}

/** Reads one `{…}` in either JSON or Gemma's own argument syntax, keeping whatever it got if it's cut off. */
private class ArgReader(private val s: String, var i: Int) {
    var cut = false
        private set
    var cutKey: String? = null
        private set

    fun obj(): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        i++ // '{'
        while (true) {
            while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++
            if (i >= s.length) { cut = true; return out }
            if (s[i] == '}') { i++; return out }
            val key = when {
                s.startsWith(QUOTE, i) || s[i] == '"' -> value().toString()
                else -> { val c = s.indexOf(':', i); if (c < 0) { cut = true; return out }; s.substring(i, c).trim().also { i = c } }
            }
            if (cut) return out
            while (i < s.length && (s[i].isWhitespace() || s[i] == ':')) i++
            out[key] = value()
            if (cut) { if (cutKey == null) cutKey = key; return out }
        }
    }

    private fun value(): Any? {
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) { cut = true; return "" }
        return when {
            s.startsWith(QUOTE, i) -> {
                val from = i + QUOTE.length
                val end = s.indexOf(QUOTE, from)
                if (end < 0) { cut = true; i = s.length; s.substring(from).let { t -> QUOTE.indices.reversed().firstOrNull { it > 0 && t.endsWith(QUOTE.take(it)) }?.let { t.dropLast(it) } ?: t } }
                else { i = end + QUOTE.length; s.substring(from, end) }
            }
            s[i] == '"' -> json()
            s[i] == '{' -> obj()
            s[i] == '[' -> {
                i++
                val items = mutableListOf<Any?>()
                while (true) {
                    while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++
                    if (i >= s.length) { cut = true; break }
                    if (s[i] == ']') { i++; break }
                    items += value()
                    if (cut) break
                }
                items
            }
            else -> {
                val from = i
                while (i < s.length && s[i] !in ",}]\n") i++
                if (i >= s.length) cut = true
                if (i == from && !cut) i++ // never stall on a stray bracket
                val raw = s.substring(from, i).trim()
                when (raw) { "null" -> null; "true" -> true; "false" -> false; else -> raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: raw }
            }
        }
    }

    private fun json(): String {
        val out = StringBuilder()
        i++
        while (i < s.length) {
            val c = s[i++]
            if (c == '"') return out.toString()
            if (c != '\\') { out.append(c); continue }
            if (i >= s.length) break
            when (val e = s[i++]) {
                'n' -> out.append('\n'); 't' -> out.append('\t'); 'r' -> out.append('\r')
                'b' -> out.append('\b'); 'f' -> out.append('\u000C')
                'u' -> { val hex = s.substring(i, minOf(i + 4, s.length)); hex.toIntOrNull(16)?.let { out.append(it.toChar()) }; i += hex.length }
                else -> out.append(e)
            }
        }
        cut = true
        return out.toString()
    }

    private companion object { const val QUOTE = "<|\"|>" }
}
