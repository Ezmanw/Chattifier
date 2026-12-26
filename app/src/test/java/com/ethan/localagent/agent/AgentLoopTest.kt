package com.ethan.localagent.agent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ethan.localagent.adb.AdbActivator
import com.ethan.localagent.data.ChatMessage
import com.ethan.localagent.data.ModelRepository
import com.ethan.localagent.data.PermissionMode
import com.ethan.localagent.data.Prefs
import com.ethan.localagent.engine.ReplyChunk
import com.ethan.localagent.engine.Session
import com.ethan.localagent.engine.SessionSource
import com.ethan.localagent.engine.ToolCallRequest
import com.ethan.localagent.engine.ToolSpec
import com.ethan.localagent.engine.Turn
import com.ethan.localagent.shell.CommandResult
import com.ethan.localagent.shell.LinuxGuest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Runs the real agent loop, tools and storage against a scripted model with a phone-sized context. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AgentLoopTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var project: File

    /** Counts what each conversation holds, like a real context window would. */
    private class FakeEngine(override val contextTokens: Int, val reply: (step: Int, said: String) -> List<ReplyChunk>) : SessionSource {
        var opened = 0; var step = 0; var peak = 0
        val prompts = mutableListOf<String>()
        private var mine: Any? = null
        override suspend fun sessionFor(owner: Any, systemPrompt: String, history: List<ChatMessage>, tools: List<ToolSpec>, forceNew: Boolean, modelId: String?, minContext: Int): Session {
            mine = owner; opened++
            var chars = systemPrompt.length + tools.sumOf { it.schemaJson.length } + history.sumOf { it.text.length }
            return object : Session {
                override val alive = true
                override fun send(turn: Turn): Flow<ReplyChunk> = flow {
                    val said = when (turn) { is Turn.User -> turn.text; is Turn.ToolResults -> turn.results.joinToString("\n") { it.second } }
                    prompts += said
                    val out = reply(step++, said)
                    chars += said.length + out.sumOf { c -> c.text.length + c.toolCalls.sumOf { it.arguments.toString().length } }
                    peak = maxOf(peak, chars / 3)
                    out.forEach { emit(it) }
                }
                override fun cancel() {}
                override fun close() {}
            }
        }
        override fun owns(owner: Any) = mine === owner
        override suspend fun resetSession(owner: Any) { mine = null }
        override fun cancel() {}
    }

    private object NoShell : LinuxGuest {
        override val ready = false
        override val rootfs = File("/nonexistent")
        override suspend fun run(command: String, workingDir: String, timeoutMs: Long, onLine: ((String) -> Unit)?): CommandResult = error("no shell")
        override fun spawn(command: String, workingDir: String, env: Map<String, String>): Process = error("no shell")
    }

    @Before fun setUp() { project = tmp.newFolder("project") }
    @After fun tearDown() { scope.cancel() }

    private fun run(engine: FakeEngine, task: String): AgentState = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = Prefs(ctx)
        prefs.update { it.copy(permissionMode = PermissionMode.ALWAYS, codeFolder = project.path, keepWorking = false, webAccess = false, phoneControl = false) }
        val http = OkHttpClient()
        val agent = AgentController(
            ctx, prefs, engine, ModelRepository(ctx, scope), NoShell, PhoneController(ctx, AdbActivator(ctx, scope), tmp.newFolder()),
            WebTools(http), OpenCode(http, NoShell, scope), CodeSessionRepository(ctx, scope), scope,
        )
        agent.start(task)
        withTimeout(20_000) { agent.state.first { it.running }; agent.state.first { !it.running } }
    }

    private fun call(name: String, vararg args: Pair<String, Any?>) = listOf(ReplyChunk(toolCalls = listOf(ToolCallRequest("1", name, mapOf(*args)))))
    private fun say(text: String) = text.chunked(7).map { ReplyChunk(it) }

    @Test fun `a whole project gets built in one go, on a small context`() {
        val files = 14
        val body = (1..90).joinToString("\n") { "val line$it = \"some ordinary code\"" }
        val done = mutableSetOf<Int>()
        fun plan() = (1..files).joinToString("\n") { "[${if (it in done) "x" else " "}] file $it" }
        val engine = FakeEngine(4096) { step, _ ->
            when {
                step == 0 -> call("update_plan", "steps" to plan())
                step % 5 == 4 -> say("I have finished this part of the project.") // the model tries to stop early, again and again
                step % 5 == 3 -> call("update_plan", "steps" to plan())
                done.size < files -> { val n = done.size + 1; done += n; call("write_file", "path" to "src/F$n.kt", "text" to body) }
                step % 5 != 0 -> call("update_plan", "steps" to plan())
                else -> say("Everything is built.")
            }
        }
        val end = run(engine, "Build the app")
        assertEquals((1..files).map { "F$it.kt" }.toSet(), File(project, "src").list()!!.toSet())
        assertEquals(body, File(project, "src/F$files.kt").readText())
        assertTrue(end.plan.all { it.status == PlanStep.Status.DONE })
        assertTrue("opened ${engine.opened}", engine.opened > 3)
        assertTrue("peak ${engine.peak} tokens", engine.peak <= 4096)
        assertTrue(engine.prompts.drop(1).any { "Task: Build the app" in it && "src/F" in it })
        assertTrue(end.events.filterIsInstance<AgentEvent.Note>().none { it.error })
    }

    @Test fun `a file that's cut off mid-write is saved, continued and never shown as chat`() {
        val q = "<|\"|>"
        val engine = FakeEngine(8192) { step, said ->
            when (step) {
                0 -> say("<|tool_call>call:write_file{path:${q}Main.kt$q,text:${q}package a\n\nfun one() = 1\nfun tw")
                1 -> { assertTrue(said, "fun one() = 1" in said && "append_file" in said); say("<|tool_call>call:append_file{path:${q}Main.kt$q,text:${q}fun two() = 2\n$q}<tool_call|>") }
                else -> say("Done.")
            }
        }
        val end = run(engine, "Write Main.kt")
        assertEquals("package a\n\nfun one() = 1\nfun two() = 2\n", File(project, "Main.kt").readText())
        assertEquals(listOf("Done."), end.events.filterIsInstance<AgentEvent.Reply>().map { it.text })
    }

    @Test fun `a model that repeats itself is stopped`() {
        val engine = FakeEngine(8192) { _, _ -> call("list_files", "path" to ".") }
        val end = run(engine, "Look around")
        assertEquals(6, engine.step)
        assertTrue(end.events.last().let { it is AgentEvent.Note && it.error })
    }

    @Test fun `a crash in the model's turn starts a clean conversation`() {
        val engine = FakeEngine(8192) { step, _ -> if (step == 0) error("context overflow") else say("Hello.") }
        val end = run(engine, "Hi")
        assertEquals(2, engine.opened)
        assertEquals("Hello.", (end.events.last() as AgentEvent.Reply).text)
        assertFalse(end.running)
    }
}
