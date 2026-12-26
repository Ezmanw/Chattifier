package com.ethan.localagent.agent

import android.app.Application
import com.ethan.localagent.data.PermissionMode
import com.ethan.localagent.data.Settings
import com.ethan.localagent.shell.CommandResult
import com.ethan.localagent.shell.LinuxGuest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Drives a real OpenCode. Off unless OPENCODE_BIN names the program and OPENCODE_HOME a home folder
 * whose config defines a model called "fake/m" that writes a.txt, runs a command, then says "All done.".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OpenCodeLiveTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `runs a task, asks permission, and stops when told to`() {
        val bin = System.getenv("OPENCODE_BIN"); val home = System.getenv("OPENCODE_HOME")
        assumeTrue(bin != null && home != null)
        val project = File(System.getenv("OPENCODE_PROJECT")!!)
        val root = tmp.newFolder().also { File(it, "usr/local/lib/node_modules/opencode-ai").mkdirs(); File(it, "usr/local/lib/node_modules/opencode-ai/package.json").writeText("{}") }
        val procs = mutableListOf<Process>()
        val guest = object : LinuxGuest {
            override val ready = true
            override val rootfs = root
            override suspend fun run(command: String, workingDir: String, timeoutMs: Long, onLine: ((String) -> Unit)?) = CommandResult(0, "")
            override fun spawn(command: String, workingDir: String, env: Map<String, String>): Process =
                ProcessBuilder("bash", "-c", command.replace("exec opencode", "exec $bin")).directory(File(workingDir)).redirectErrorStream(true)
                    .apply { environment().putAll(env); environment()["HOME"] = home }.start().also { procs += it }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val oc = OpenCode(OkHttpClient(), guest, scope)
        val settings = Settings(openCodeModel = "fake/m", permissionMode = PermissionMode.ASK, allowedCommands = emptySet())
        try {
            runBlocking {
                val seen = mutableListOf<OpenCodeEvent>()
                var session: String? = null
                withTimeout(40_000) {
                    oc.run(project.path, settings, "make a file", null, { session = it }) { e, answer ->
                        seen += e
                        if (e is OpenCodeEvent.Permission) answer(Decision.ALLOW)
                    }
                }
                assertEquals(listOf("Edit a.txt", "Run echo hi && cat a.txt"), seen.filterIsInstance<OpenCodeEvent.Permission>().map { it.summary })
                assertEquals("All done.", seen.filterIsInstance<OpenCodeEvent.Text>().last().text)
                assertEquals("hello\n", File(project, "a.txt").readText())
                assertTrue(oc.models.value.any { it.free })

                // Stop while it waits for an answer: the run must end promptly, not hang on the stream.
                File(project, "a.txt").delete()
                val job = scope.launch { oc.run(project.path, settings, "again", null, {}) { e, _ -> if (e is OpenCodeEvent.Permission) delay(60_000) } }
                delay(4_000)
                withTimeout(5_000) { job.cancel(); job.join() }
                assertTrue(!File(project, "a.txt").exists())
            }
        } finally { procs.forEach { it.destroy() } }
    }
}
