package com.ethan.localagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMemoryTest {
    @Test fun `plans are read in the shapes models write them`() {
        val s = PlanStep.parse("[x] set up\n- [ ] write theme\n2. [~] main screen\n* tests\n\n[X] [docs](a.md)")
        assertEquals(listOf("set up", "write theme", "main screen", "tests", "[docs](a.md)"), s.map { it.text })
        assertEquals("DONE,TODO,DOING,TODO,DONE", s.joinToString(",") { it.status.name })
        assertEquals(s, PlanStep.parse(PlanStep.render(s)))
    }

    @Test fun `the brief keeps the goal and fits`() {
        val w = WorkLog("Build a file explorer")
        repeat(60) { w.record("write_file", mapOf("path" to "src/File$it.kt", "text" to "x"), "Wrote src/File$it.kt", true) }
        val b = w.brief(PlanStep.parse("[x] a\n[ ] settings screen"), "error: ".repeat(4_000) + "THE END", 3_000)
        assertTrue("${b.length}", b.length <= 3_000)
        for (t in listOf("Build a file explorer", "[ ] settings screen", "File59.kt", "THE END")) assertTrue(t, t in b)
    }

    @Test fun `repeated calls are counted`() {
        val w = WorkLog("t")
        repeat(3) { w.record("read_file", mapOf("path" to "a"), "Read a", true) }
        assertEquals(3, w.repeats)
        w.record("read_file", mapOf("path" to "b"), "Read b", true)
        assertEquals(1, w.repeats)
    }

    @Test fun `an unfinished plan keeps the agent going, a question or a finished one doesn't`() {
        val open = PlanStep.parse("[x] a\n[ ] b"); val done = PlanStep.parse("[x] a")
        assertTrue("- b" in Momentum.nudge("I've done the first part.", open, 0, true)!!)
        assertNull(Momentum.nudge("Which colour do you want?", open, 0, true))
        assertNull(Momentum.nudge("All finished.", done, 0, true))
        assertNull(Momentum.nudge("Still going", open, 3, true))
        assertNotNull(Momentum.nudge("", done, 0, true))
    }

    @Test fun `long code in chat is sent to a file, short examples aren't`() {
        val long = "Here:\n```kotlin\n" + "val x = 1\n".repeat(30) + "```"
        assertNotNull(Momentum.nudge(long, emptyList(), 0, false))
        assertNull(Momentum.nudge(long, emptyList(), 1, false))
        assertNull(Momentum.nudge("```\nls\n```", emptyList(), 0, false))
    }
}
