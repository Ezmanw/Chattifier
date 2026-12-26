package com.ethan.localagent.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.Settings
import com.ethan.localagent.adb.AdbActivator
import com.ethan.localagent.data.Attachment
import com.ethan.localagent.data.AttachmentKind
import com.ethan.localagent.phone.ScreenService
import com.ethan.localagent.phone.ScreenSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/**
 * Lets the agent see and drive the phone. The accessibility service does the work: it reads the
 * screen as a numbered list of buttons and fields, which even a small text-only model can use. The
 * wireless-debugging link is a fallback for tapping, and the only way to run adb_shell.
 */
class PhoneController(private val context: Context, private val adb: AdbActivator, private val captureDir: File) {

    data class Shot(val attachment: Attachment, val width: Int, val height: Int)

    private val service: ScreenService? get() = ScreenService.active.value
    val ready: Boolean get() = service != null
    val adbLinked: Boolean get() = adb.linked

    private var last: ScreenSnapshot? = null
    /** Screen pixels per screenshot pixel. The model taps in the coordinates of the image it was shown. */
    private var shotScale = 1f

    /** Gets phone control ready for a task: turns the service on through ADB if the phone is paired. */
    suspend fun startSession() {
        last = null; shotScale = 1f
        if (!ready) enableThroughAdb()
        if (adbLinked) adb.keepConnected()
    }

    fun endSession() { last = null; adb.releaseConnection() }

    /** Switches the accessibility service on without a trip through Settings. False if ADB isn't available. */
    suspend fun enableThroughAdb(): Boolean = withContext(Dispatchers.IO) {
        if (ready) return@withContext true
        runCatching {
            if (!adb.ensureConnected()) return@runCatching false
            val name = ComponentName(context, ScreenService::class.java).flattenToString()
            // Android 13+ blocks this for sideloaded apps until the restriction is lifted.
            adb.runShell("cmd appops set ${context.packageName} ACCESS_RESTRICTED_SETTINGS allow")
            val others = adb.runShell("settings get secure enabled_accessibility_services").second.trim()
                .split(':').filter { it.isNotBlank() && it != "null" && ScreenService::class.java.name !in it }
            adb.runShell("settings put secure enabled_accessibility_services ${shellArg((others + name).joinToString(":"))} && settings put secure accessibility_enabled 1")
            withTimeoutOrNull(5_000) { ScreenService.active.first { it != null } } != null
        }.getOrDefault(false)
    }

    fun openAccessibilitySettings() {
        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** The screen as an app-private JPEG, downscaled for the vision encoder. */
    suspend fun screenshot(): Shot = withContext(Dispatchers.IO) {
        val s = service
        val full = if (s != null) s.screenshot() else {
            val png = adb.screenshot()
            BitmapFactory.decodeByteArray(png, 0, png.size) ?: error("Couldn't read the screenshot")
        }
        val scale = (1280f / maxOf(full.width, full.height)).coerceAtMost(1f)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
        shotScale = full.width.toFloat() / scaled.width
        val file = File(captureDir, "screen_${UUID.randomUUID().toString().take(8)}.jpg").apply { parentFile?.mkdirs() }
        file.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        val shot = Shot(Attachment(AttachmentKind.IMAGE, file.absolutePath, "screen"), scaled.width, scaled.height)
        if (scaled !== full) scaled.recycle()
        full.recycle()
        shot
    }

    suspend fun run(name: String, args: Map<String, Any?>): ToolOutcome = withContext(Dispatchers.IO) {
        try {
            when (name) {
                "read_screen" -> ToolOutcome(look(), ok = true)
                "screen_tap" -> tap(args)
                "screen_swipe" -> swipe(args)
                "screen_type" -> {
                    val t = args.str("text").orEmpty()
                    val typed = service?.type(t) == true || (service == null || adbLinked) && input("text ${shellArg(t.replace(" ", "%s"))}")
                    after(typed, "Typed “${t.take(60)}”", "No text field is focused. Tap the field first.")
                }
                "screen_key" -> {
                    val key = args.str("key").orEmpty()
                    val done = service?.key(key)
                    val pressed = done == true || (service == null || adbLinked) && input("keyevent ${shellArg(keycode(key))}")
                    after(pressed, "Pressed $key", "Couldn't press $key")
                }
                "open_app" -> openApp((args.str("app") ?: args.str("package")).orEmpty())
                "adb_shell" -> {
                    val cmd = args.str("command").orEmpty()
                    val (ok, out) = adb.runShell(cmd)
                    ToolOutcome("$ $cmd\n$out", ok = ok)
                }
                else -> ToolOutcome("Unknown phone tool '$name'", ok = false)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            ToolOutcome("Error: ${e.message}" + if (ready) "" else "\n$OFF", ok = false)
        }
    }

    private fun look(): String {
        val s = service ?: error(OFF)
        val snap = s.read().also { last = it }
        val where = if (snap.app == context.packageName) "Chattifier itself (use open_app to go where you need)" else appLabel(snap.app)
        return "On screen: $where\n" + snap.text.ifBlank { "(nothing readable; this app may draw its own screen, so try take_screenshot if you have it)" }
    }

    /** After every action the model gets the new screen, so it never acts on a stale one. */
    private suspend fun after(ok: Boolean, done: String, failed: String): ToolOutcome {
        if (ok) delay(900)
        val now = if (service != null) "\n\n" + look() else ""
        return ToolOutcome((if (ok) done else failed) + now, ok)
    }

    private suspend fun tap(args: Map<String, Any?>): ToolOutcome {
        val id = args.int("element")
        if (id != null) {
            val s = service ?: error(OFF)
            val e = (last ?: s.read().also { last = it }).elements.getOrNull(id - 1)
                ?: return after(false, "", "There's no element $id. These are the current ones:")
            return after(s.tap(e), "Tapped ${e.line.substringAfter("] ")}", "Element $id is gone. These are the current ones:")
        }
        val x = args.int("x"); val y = args.int("y")
        if (x == null || y == null) return ToolOutcome("Give an element number from read_screen, or x and y from a screenshot.", ok = false)
        val px = x * shotScale; val py = y * shotScale
        val ok = service?.tap(px, py) ?: input("tap ${px.toInt()} ${py.toInt()}")
        return after(ok, "Tapped $x, $y", "The tap didn't go through")
    }

    private suspend fun swipe(args: Map<String, Any?>): ToolOutcome {
        val m = context.resources.displayMetrics
        val w = m.widthPixels.toFloat(); val h = m.heightPixels.toFloat()
        // "down" means show what's further down, so the finger moves up.
        val p = when (args.str("direction")?.lowercase()) {
            "down" -> listOf(w / 2, h * .72f, w / 2, h * .28f)
            "up" -> listOf(w / 2, h * .28f, w / 2, h * .72f)
            "right" -> listOf(w * .85f, h / 2, w * .15f, h / 2)
            "left" -> listOf(w * .15f, h / 2, w * .85f, h / 2)
            else -> return ToolOutcome("direction must be up, down, left or right", ok = false)
        }
        val ok = service?.swipe(p[0], p[1], p[2], p[3], 350) ?: input("swipe ${p.joinToString(" ") { it.toInt().toString() }} 350")
        return after(ok, "Scrolled ${args.str("direction")}", "The swipe didn't go through")
    }

    private fun input(cmd: String): Boolean = adb.runShell("input $cmd").first

    private data class App(val label: String, val pkg: String)

    private fun installed(): List<App> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }.distinctBy { it.pkg }
    }

    private fun appLabel(pkg: String) = runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() } }.getOrDefault(pkg.ifEmpty { "unknown app" })

    private suspend fun openApp(query: String): ToolOutcome {
        if (query.isBlank()) return ToolOutcome("Give the app's name, e.g. \"YouTube\"", ok = false)
        val apps = installed()
        val pkg = matchApp(query, apps.map { it.label to it.pkg })
            ?: return ToolOutcome("No installed app is called \"$query\". Installed: ${apps.map { it.label }.sorted().joinToString().take(1500)}", ok = false)
        val s = service
        // Only a visible app or an active accessibility service may open screens from the background.
        val ok = if (s != null) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: error("$pkg can't be opened")
            s.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)); true
        } else adb.runShell("monkey -p ${shellArg(pkg)} -c android.intent.category.LAUNCHER 1").first
        if (ok) delay(900) // cold starts need longer than a tap
        return after(ok, "Opened ${appLabel(pkg)}", "Couldn't open ${appLabel(pkg)}")
    }

    private fun keycode(key: String): String = when (key.lowercase()) {
        "back" -> "4"; "home" -> "3"; "enter" -> "66"; "tab" -> "61"; "delete", "backspace" -> "67"
        "recents", "overview" -> "187"; "up" -> "19"; "down" -> "20"; "left" -> "21"; "right" -> "22"
        "space" -> "62"; "search" -> "84"; else -> key
    }

    private fun shellArg(s: String) = "'" + s.replace("'", "'\\''") + "'"

    companion object {
        private const val OFF = "Phone control is off. The user can turn it on in Code settings › Phone control."

        /** Finds an app by package, exact name, or the closest name that contains the words asked for. */
        internal fun matchApp(query: String, apps: List<Pair<String, String>>): String? {
            val q = query.trim().lowercase()
            fun squash(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
            val word = squash(if ('.' in q) q.substringAfterLast('.') else q.removeSuffix(" app"))
            return apps.firstOrNull { it.second.equals(q, true) }?.second
                ?: apps.firstOrNull { squash(it.first) == word }?.second
                ?: if (word.length < 2) null else apps.filter { word in squash(it.first) }.minByOrNull { it.first.length }?.second
                    ?: apps.filter { it.second.split('.').any { part -> part.equals(word, true) } }.minByOrNull { it.second.length }?.second
        }
    }
}

/** Tool specs offered only when the user turns on phone control. */
val PHONE_TOOLS = listOf(
    AgentTool("read_screen", "Read what's on the phone's screen now, as text plus a numbered list of buttons and fields.", ToolKind.PHONE, emptyList()),
    AgentTool("take_screenshot", "See the screen as a picture. Only needed when read_screen isn't enough.", ToolKind.PHONE, emptyList()),
    AgentTool("open_app", "Open an app by name, e.g. YouTube.", ToolKind.PHONE, listOf(AgentTool.Param("app", "string", "App name"))),
    AgentTool("screen_tap", "Tap an element by its number from the latest screen. Use x and y only with a screenshot.", ToolKind.PHONE, listOf(AgentTool.Param("element", "integer", "Element number", required = false), AgentTool.Param("x", "integer", "x in the screenshot", required = false), AgentTool.Param("y", "integer", "y in the screenshot", required = false))),
    AgentTool("screen_swipe", "Scroll the screen. 'down' shows what's further down.", ToolKind.PHONE, listOf(AgentTool.Param("direction", "string", "up, down, left or right"))),
    AgentTool("screen_type", "Type into the focused field. Tap the field first.", ToolKind.PHONE, listOf(AgentTool.Param("text", "string", "Text to type"))),
    AgentTool("screen_key", "Press back, home, enter, recents, notifications, or clear (empties the field).", ToolKind.PHONE, listOf(AgentTool.Param("key", "string", "Key name"))),
    AgentTool("adb_shell", "Run an Android shell command with ADB rights (dumpsys, pm, settings, am). Not the project's Linux shell.", ToolKind.COMMAND, listOf(AgentTool.Param("command", "string", "The command"))),
)
