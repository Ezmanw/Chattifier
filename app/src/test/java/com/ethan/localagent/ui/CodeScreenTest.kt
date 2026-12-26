package com.ethan.localagent.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ethan.localagent.agent.AgentEvent
import com.ethan.localagent.agent.AgentState
import com.ethan.localagent.agent.Approval
import com.ethan.localagent.agent.Decision
import com.ethan.localagent.agent.OpenCodeModel
import com.ethan.localagent.agent.OpenCodeState
import com.ethan.localagent.agent.PlanStep
import com.ethan.localagent.data.CodeEngine
import com.ethan.localagent.data.PermissionMode
import com.ethan.localagent.data.Settings
import com.ethan.localagent.data.ThemeMode
import com.ethan.localagent.ui.code.CodeContent
import com.ethan.localagent.ui.code.EngineChoices
import com.ethan.localagent.ui.code.EngineSheetContent
import com.ethan.localagent.ui.theme.LocalAgentTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Renders the Code screen in its main states. Set SHOTS to a folder to keep the pictures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h960dp-xhdpi")
class CodeScreenTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val base = Settings(codeFolder = "/storage/emulated/0/PFiles", permissionMode = PermissionMode.ALWAYS)
    private val plan = PlanStep.parse("[x] Set up the Gradle project\n[x] Theme and colours\n[~] File list screen\n[ ] Copy, move and delete\n[ ] Search")
    private val done = AgentEvent.Tool.Status.Done
    private val events = listOf(
        AgentEvent.Task("1", "Build a Material 3 file explorer app"),
        AgentEvent.Reply("2", "I'll set up the project first, then build each screen.", false),
        AgentEvent.Tool("3", "write_file", "Wrote ui/theme/Theme.kt", done, "Wrote", "+46 −0"),
        AgentEvent.Tool("4", "run_command", "Ran ./gradlew assembleDebug", AgentEvent.Tool.Status.Failed, "e: MainActivity.kt:12 Unresolved reference 'dp'\nBUILD FAILED in 12s\n[exit 1]"),
        AgentEvent.Tool("5", "edit_file", "Edited MainActivity.kt", done, "Edited", "+1 −3"),
        AgentEvent.Reply("6", "Here's the idea:\n```kotlin\n" + (1..20).joinToString("\n") { "val line$it = $it" } + "\n```", false),
    )

    @Composable private fun Screen(state: AgentState, settings: Settings = base, engine: String = "Gemma 4 E2B · NPU", onDecide: (Decision) -> Unit = {}, onSend: (String) -> Unit = {}) =
        CodeContent(state, settings, engine, {}, {}, {}, {}, {}, {}, {}, onSend, {}, {}, onDecide)

    private fun show(name: String, theme: ThemeMode = ThemeMode.DARK, content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false // loading indicators never settle
        rule.setContent { LocalAgentTheme(theme, dynamic = false) { Surface(androidx.compose.ui.Modifier.fillMaxSize()) { content() } } }
        repeat(6) { rule.mainClock.advanceTimeBy(300) }
        shoot(name)
    }

    private fun shoot(name: String) {
        val dir = System.getenv("SHOTS") ?: return
        val v = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun empty() {
        var sent = ""
        show("empty") { Screen(AgentState(), onSend = { sent = it }) }
        rule.onNodeWithText("Explain this project").performClick()
        rule.mainClock.advanceTimeBy(300)
        rule.onNodeWithContentDescription("Start").performClick()
        assertEquals("Explain what this project does and how it's organised", sent)
    }

    @Test fun working() {
        show("working") { Screen(AgentState(running = true, startedAt = System.currentTimeMillis() - 83_000, events = events, plan = plan, activity = "Writing… 46 lines")) }
        rule.onNodeWithText("Writing… 46 lines").assertIsDisplayed() // opens at the latest activity
        rule.onNodeWithContentDescription("Show the plan").performClick()
        repeat(4) { rule.mainClock.advanceTimeBy(300) }
        rule.onNodeWithText("Copy, move and delete").assertExists()
        shoot("plan")
    }

    @Test fun approval() {
        var said: Decision? = null
        show("approval", ThemeMode.LIGHT) {
            Screen(AgentState(running = true, events = events.take(3), plan = plan, approval = Approval("a", "bash", "Run npm install", "npm install && npm test", "npm install && npm test")), base.copy(codeEngine = CodeEngine.OPENCODE, permissionMode = PermissionMode.ASK), "DeepSeek V4.1 Flash", onDecide = { said = it })
        }
        rule.onNodeWithText("Allow").performClick()
        assertEquals(Decision.ALLOW, said)
    }

    @Test fun engine() = show("engine") {
        Column {
            EngineSheetContent(
                base.copy(codeEngine = CodeEngine.OPENCODE),
                EngineChoices(openCode = OpenCodeState.Installed, openCodeModels = listOf(OpenCodeModel("opencode/big-pickle", "Big Pickle", true, 200_000, false), OpenCodeModel("opencode/x", "DeepSeek V4.1 Flash", true, 200_000, true))),
                {}, {}, {}, {}, {},
            )
        }
    }
}
