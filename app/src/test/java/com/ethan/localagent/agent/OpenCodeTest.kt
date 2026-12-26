package com.ethan.localagent.agent

import com.ethan.localagent.agent.AgentEvent.Tool.Status
import com.ethan.localagent.data.PermissionMode
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replays events recorded from OpenCode 1.19.6 writing a file, running a command and keeping a to-do list. */
class OpenCodeTest {
    private val lines = javaClass.getResource("/opencode-events.txt")!!.readText().lines().filter { it.isNotBlank() }.map { agentJson.parseToJsonElement(it.removePrefix("data:").trim()).jsonObject }
    private val events = EventReader("ses_d4c8cf0f5ffevkMgQW3731Y6pV").let { r -> lines.flatMap(r::read) }

    @Test fun `a recorded run reads correctly`() {
        assertEquals(OpenCodeEvent.Connected, events.first())
        assertEquals(OpenCodeEvent.Idle, events.last())
        assertEquals(1, events.count { it is OpenCodeEvent.Idle })
        val texts = events.filterIsInstance<OpenCodeEvent.Text>().groupBy { it.id }.values.map { it.last().text.trim() }
        assertEquals(listOf("I'll write it.", "All done."), texts) // and not the user's own message
        val tools = events.filterIsInstance<OpenCodeEvent.Tool>().filter { it.status == Status.Done }
        assertEquals(listOf("Wrote a.txt", "Ran echo hi && cat a.txt"), tools.map { it.summary })
        assertEquals("+1 −0", tools[0].diff)
        assertEquals("hi\nhello\n", tools[1].output)
        assertEquals("[x] one\n[ ] two", PlanStep.render(events.filterIsInstance<OpenCodeEvent.Plan>().last().steps))
    }

    @Test fun `permission requests say what they're for`() {
        val (edit, bash) = events.filterIsInstance<OpenCodeEvent.Permission>()
        assertEquals("Edit a.txt", edit.summary)
        assertTrue(edit.detail, edit.detail.startsWith("@@") && "+hello" in edit.detail)
        assertEquals("echo hi && cat a.txt", bash.command)
    }

    @Test fun `other sessions are ignored`() {
        assertTrue(EventReader("ses_other").let { r -> lines.flatMap(r::read) }.none { it is OpenCodeEvent.Text || it is OpenCodeEvent.Idle })
    }

    @Test fun `config follows the permission mode`() {
        val ask = OpenCode.config(PermissionMode.ASK, setOf("git"), false)
        assertTrue(ask, "\"edit\":\"ask\"" in ask && "\"bash\":{\"*\":\"ask\",\"git\":\"allow\",\"git *\":\"allow\"}" in ask && "\"webfetch\":\"deny\"" in ask)
        assertTrue("\"bash\":\"allow\"" in OpenCode.config(PermissionMode.ALWAYS, emptySet(), true))
    }

    @Test fun `models are listed free first`() {
        fun m(id: String, cost: Int, extra: String = "") = """"$id":{"id":"$id","name":"$id Free","capabilities":{"toolcall":true,"input":{"image":true}},"cost":{"input":$cost,"output":$cost},"limit":{"context":200000}$extra}"""
        val list = OpenCode.parseModels(agentJson.parseToJsonElement("""{"providers":[{"id":"opencode","models":{${m("paid", 3)},${m("big-pickle", 0)},${m("old", 0, ",\"status\":\"deprecated\"")}}}]}"""))
        assertEquals(listOf("opencode/big-pickle", "opencode/paid"), list.map { it.id })
        assertTrue(list[0].free && list[0].images && list[0].context == 200_000)
        assertEquals("opencode/big-pickle", OpenCode.pickModel("opencode/gone", list)!!.id)
    }
}
