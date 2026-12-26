package com.ethan.localagent.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Something on screen the agent can act on, numbered so a small model never has to guess pixels. */
class ScreenElement(val node: AccessibilityNodeInfo, val bounds: Rect, val line: String)

class ScreenSnapshot(val app: String, val elements: List<ScreenElement>, val text: String)

/**
 * Android's own way for an app to see and use the screen. Unlike the wireless-debugging link it
 * needs no Wi-Fi, can't drop halfway through a tap, and gives the names of buttons instead of
 * just pixels. It does nothing by itself: only [com.ethan.localagent.agent.PhoneController] calls it.
 */
class ScreenService : AccessibilityService() {

    override fun onServiceConnected() { _active.value = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: Intent?): Boolean { _active.value = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (_active.value === this) _active.value = null; super.onDestroy() }

    // ---- Seeing ----

    fun read(): ScreenSnapshot {
        val open = windows.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
        // Front-most first. The status bar and other thin system strips are noise.
        val screen = Rect().also { r -> windows.orEmpty().forEach { w -> r.union(Rect().also(w::getBoundsInScreen)) } }
        val roots = open.sortedByDescending { it.layer }
            .filter { w -> w.type == AccessibilityWindowInfo.TYPE_APPLICATION || Rect().also(w::getBoundsInScreen).height() > screen.height() / 4 }
            .mapNotNull { it.root }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
        val elements = mutableListOf<ScreenElement>()
        val out = StringBuilder()
        for (root in roots.take(3)) walk(root, false, elements, out, screen)
        return ScreenSnapshot(roots.firstOrNull()?.packageName?.toString().orEmpty(), elements, out.toString().trimEnd())
    }

    private fun walk(n: AccessibilityNodeInfo, covered: Boolean, into: MutableList<ScreenElement>, out: StringBuilder, screen: Rect) {
        if (!n.isVisibleToUser || into.size >= MAX_ELEMENTS || out.length > MAX_CHARS) return
        val bounds = Rect().also(n::getBoundsInScreen)
        val onScreen = !bounds.isEmpty && (screen.isEmpty || Rect.intersects(bounds, screen))
        val own = label(n)
        var inside = covered
        if (onScreen && (n.isClickable || n.isEditable || n.isCheckable)) {
            val name = own.ifEmpty { descendantText(n) }.ifEmpty { n.viewIdResourceName?.substringAfterLast('/')?.replace('_', ' ').orEmpty() }
            val kind = when {
                n.isEditable -> "field"
                n.isCheckable -> if (n.isChecked) "switch, on" else "switch, off"
                else -> "button"
            }
            val line = buildString {
                append('[').append(into.size + 1).append("] ").append(kind).append(" \"").append(name.take(90)).append('"')
                if (n.isFocused && n.isEditable) append(" (focused)")
                if (!n.isEnabled) append(" (disabled)")
            }
            into += ScreenElement(n, bounds, line)
            out.append(line).append('\n')
            inside = true
        } else if (onScreen && !covered && own.isNotEmpty()) {
            out.append(own.take(200)).append('\n')
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, inside, into, out, screen) }
    }

    private fun label(n: AccessibilityNodeInfo): String {
        val hint = n.hintText?.toString().orEmpty()
        val text = when {
            n.isPassword -> "password"
            n.isShowingHintText -> hint
            else -> n.text?.toString()?.ifBlank { null } ?: n.contentDescription?.toString()?.ifBlank { null } ?: hint
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }

    private fun descendantText(n: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 6) return ""
        val parts = mutableListOf<String>()
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            if (c.isClickable) continue
            val t = label(c).ifEmpty { descendantText(c, depth + 1) }
            if (t.isNotEmpty()) parts += t
            if (parts.sumOf { it.length } > 90) break
        }
        return parts.joinToString(" · ")
    }

    suspend fun screenshot(): Bitmap {
        // Android allows about one accessibility screenshot a second, and says so with an error.
        repeat(3) {
            val result = CompletableDeferred<Result<Bitmap>>()
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(s: ScreenshotResult) {
                    result.complete(runCatching {
                        s.hardwareBuffer.use { hb ->
                            Bitmap.wrapHardwareBuffer(hb, s.colorSpace)!!.copy(Bitmap.Config.ARGB_8888, false)
                        }
                    })
                }
                override fun onFailure(code: Int) { result.complete(Result.failure(ScreenshotError(code))) }
            })
            val r = withTimeoutOrNull(5_000) { result.await() } ?: error("Android didn't return a screenshot")
            val err = r.exceptionOrNull() ?: return r.getOrThrow()
            if ((err as? ScreenshotError)?.code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) throw err
            delay(1_100)
        }
        error("Android is limiting screenshots. Try again in a moment.")
    }

    private class ScreenshotError(val code: Int) : Exception(
        if (code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) "This app blocks screenshots. Use read_screen instead." else "Android refused the screenshot (error $code)",
    )

    // ---- Doing ----

    suspend fun tap(e: ScreenElement): Boolean {
        // Real clicks land even if the item is half hidden or the keyboard is over it.
        if (!e.node.refresh()) return false
        if (e.node.isEditable) e.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (e.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val b = Rect().also(e.node::getBoundsInScreen)
        return tap(b.exactCenterX(), b.exactCenterY())
    }

    suspend fun tap(x: Float, y: Float, ms: Long = 60): Boolean = gesture(Path().apply { moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f)) }, ms)

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean =
        gesture(Path().apply { moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f)); lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f)) }, ms.coerceIn(50, 5_000))

    private suspend fun gesture(path: Path, ms: Long): Boolean {
        val done = CompletableDeferred<Boolean>()
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { done.complete(true) }
            override fun onCancelled(d: GestureDescription?) { done.complete(false) }
        }, null)
        return sent && withTimeoutOrNull(ms + 3_000) { done.await() } == true
    }

    fun type(text: String): Boolean {
        val field = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable } ?: return false
        val before = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, before + text) }
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Null when this key has no accessibility equivalent. */
    fun key(name: String): Boolean? = when (name.lowercase()) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents", "overview" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "enter", "search" -> findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
        "clear" -> findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") },
        ) ?: false
        else -> null
    }

    companion object {
        private const val MAX_ELEMENTS = 70
        private const val MAX_CHARS = 6_000
        private val _active = MutableStateFlow<ScreenService?>(null)
        /** The running service, or null while the user has it switched off. */
        val active: StateFlow<ScreenService?> = _active.asStateFlow()
    }
}
