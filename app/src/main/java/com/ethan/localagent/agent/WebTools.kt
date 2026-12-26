package com.ethan.localagent.agent

import com.ethan.localagent.engine.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Internet access for the on-device agent: search the web and read pages as plain text. */
class WebTools(http: OkHttpClient) {
    private val client = http.newBuilder()
        .callTimeout(45, TimeUnit.SECONDS)
        // Pages can redirect anywhere; keep the agent off this phone's own servers and the home network.
        .addNetworkInterceptor { chain ->
            val ip = chain.connection()?.route()?.socketAddress?.address
            if (ip != null && isPrivate(ip)) throw IOException("That address is on the local network, not the internet")
            chain.proceed(chain.request())
        }
        .build()

    suspend fun run(name: String, args: Map<String, Any?>): ToolOutcome = withContext(Dispatchers.IO) {
        try {
            when (name) {
                "web_search" -> search(args.str("query")?.takeIf { it.isNotBlank() } ?: error("query is required"))
                "web_fetch" -> fetch(args.str("url")?.trim() ?: error("url is required"))
                else -> ToolOutcome("Unknown web tool '$name'", ok = false)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            ToolOutcome("Error: ${e.message ?: "couldn't reach the internet"}", ok = false)
        }
    }

    private suspend fun fetch(raw: String): ToolOutcome {
        val withScheme = if ("://" in raw) raw.replaceFirst("http://", "https://") else "https://$raw"
        val url = withScheme.toHttpUrlOrNull() ?: error("That isn't a web address")
        val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android) Chattifier").build()
        return runInterruptible {
            client.newCall(req).execute().use { r ->
                val type = r.body.contentType()
                if (type != null && type.type != "text" && listOf("json", "xml", "javascript").none { it in type.subtype }) {
                    return@use ToolOutcome("$url is ${type.type}/${type.subtype}, not text", ok = false)
                }
                val source = r.body.source()
                source.request(MAX_BYTES)
                val body = source.buffer.snapshot(minOf(source.buffer.size, MAX_BYTES).toInt()).string(type?.charset() ?: Charsets.UTF_8)
                val text = if (type?.subtype?.contains("html") == true || body.trimStart().startsWith("<!doctype html", true)) htmlToText(body) else body
                ToolOutcome(if (r.isSuccessful) text.ifBlank { "(the page has no readable text)" } else "HTTP ${r.code}\n${text.take(500)}", ok = r.isSuccessful)
            }
        }
    }

    /** Exa's public search endpoint, which needs no account. */
    private suspend fun search(query: String): ToolOutcome {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            putJsonObject("params") {
                put("name", "web_search_exa")
                putJsonObject("arguments") { put("query", query); put("numResults", 5) }
            }
        }
        val req = Request.Builder().url("https://mcp.exa.ai/mcp")
            .header("Accept", "application/json, text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return runInterruptible {
            client.newCall(req).execute().use { r ->
                val raw = r.body.string()
                if (!r.isSuccessful) return@use ToolOutcome("Search failed (HTTP ${r.code}). Try web_fetch with an address you know.", ok = false)
                ToolOutcome(searchText(raw).ifBlank { "No results" }, ok = true)
            }
        }
    }

    companion object {
        private const val MAX_BYTES = 1_500_000L

        internal fun isPrivate(ip: InetAddress): Boolean {
            val b = ip.address
            return ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress || ip.isAnyLocalAddress || ip.isMulticastAddress ||
                (b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc) || // fc00::/7
                (b.size == 4 && b[0].toInt() == 100 && (b[1].toInt() and 0xc0) == 64) // carrier NAT / Tailscale
        }

        internal fun searchText(raw: String): String {
            val json = raw.lineSequence().firstOrNull { it.startsWith("data:") }?.removePrefix("data:") ?: raw
            return agentJson.parseToJsonElement(json).jsonObject["result"]?.jsonObject?.get("content")?.jsonArray
                ?.joinToString("\n") { it.jsonObject["text"]?.jsonPrimitive?.content.orEmpty() }.orEmpty()
        }

        internal fun htmlToText(html: String): String = html
            .replace(Regex("(?is)<(script|style|noscript|svg|head|nav|footer)\\b.*?</\\1\\s*>"), "")
            .replace(Regex("(?s)<!--.*?-->"), "")
            .replace(Regex("(?i)<(br|/p|/div|/li|/tr|/h[1-6]|/pre|/section)\\b[^>]*>"), "\n")
            .replace(Regex("(?i)<li\\b[^>]*>"), "- ")
            .replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
            .replace("&amp;", "&")
            .lines().joinToString("\n") { it.trimEnd() }
            .replace(Regex("\\n\\s*\\n(\\s*\\n)+"), "\n\n")
            .trim()
    }
}

val WEB_TOOLS = listOf(
    AgentTool("web_search", "Search the internet. Returns titles, addresses and excerpts.", ToolKind.WEB, listOf(AgentTool.Param("query", "string", "What to look for"))),
    AgentTool("web_fetch", "Read a web page or a raw file from the internet as text.", ToolKind.WEB, listOf(AgentTool.Param("url", "string", "The https address"))),
)

internal fun List<AgentTool>.specs() = map { ToolSpec(it.name, it.schema) }
