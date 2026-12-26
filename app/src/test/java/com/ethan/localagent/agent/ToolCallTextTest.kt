package com.ethan.localagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallTextTest {
    private val known = setOf("write_file", "read_file", "run_command", "update_plan")
    private val q = "<|\"|>"

    @Test fun `a cut-off Gemma call never reaches the chat`() {
        // The exact failure from the bug report: markup and a source file shown as the reply.
        val raw = "<|tool_call>call:write_file{content:${q}package com.example\n\nimport android.os.Build\n\nfun a() {\n    val x = if (dark) {"
        val p = ToolCallText.parse(raw, known)
        assertEquals("", p.text)
        assertTrue(p.calls.isEmpty())
        assertEquals("write_file", p.cut!!.name)
        assertEquals("content", p.cutKey)
        assertTrue(p.cut!!.arguments["content"].toString().endsWith("if (dark) {"))
    }

    @Test fun `a cut-off call keeps the arguments that did arrive`() {
        val p = ToolCallText.parse("Writing it.<|tool_call>call:write_file{path:${q}a/B.kt$q,text:${q}line one\nline two\nli<|\"", known)
        assertEquals("Writing it.", p.text)
        assertEquals("a/B.kt", p.cut!!.arguments["path"])
        assertEquals("line one\nline two\nli", p.cut!!.arguments["text"])
        assertEquals("text", p.cutKey)
    }

    @Test fun `complete Gemma calls are recovered with braces, commas and quotes inside`() {
        val code = "fun f(a: Int, b: Int) { println(\"{\$a, }\") }"
        val p = ToolCallText.parse("<|tool_call>call:write_file{path:${q}F.kt$q,text:$q$code$q}<tool_call|><|tool_call>call:read_file{path:${q}F.kt$q,start_line:3}<tool_call|> ok", known)
        assertNull(p.cut)
        assertEquals(listOf("write_file", "read_file"), p.calls.map { it.name })
        assertEquals(code, p.calls[0].arguments["text"])
        assertEquals(3L, p.calls[1].arguments["start_line"])
        assertEquals("ok", p.text)
    }

    @Test fun `JSON calls survive code fences inside a string`() {
        val p = ToolCallText.parse("Sure.\n```tool\n{\"name\": \"write_file\", \"arguments\": {\"path\": \"R.md\", \"text\": \"a\\n```kt\\nx }\\n```\\n\\u00e9\"}}\n```", known)
        assertEquals("a\n```kt\nx }\n```\né", p.calls.single().arguments["text"])
        assertEquals("Sure.", p.text)
        assertEquals("ls", ToolCallText.parse("<tool_call>{\"name\":\"run_command\",\"arguments\":{\"command\":\"ls\"}}</tool_call>", known).calls.single().arguments["command"])
    }

    @Test fun `ordinary replies are left alone`() {
        for (t in listOf("All done.", "Use `a < b` here", "```toolchain\nx\n```", "```kotlin\nval x = 1\n```", "I'd call:nobody{here}")) {
            val p = ToolCallText.parse(t, known)
            assertEquals(t, p.text); assertTrue(p.calls.isEmpty()); assertNull(p.cut)
        }
    }

    @Test fun `streaming hides markup from its first character`() {
        val full = "Okay. <|tool_call>call:read_file{path:${q}x$q}"
        for (n in 1..full.length) assertTrue(ToolCallText.visible(full.take(n)), "Okay.".startsWith(ToolCallText.visible(full.take(n))))
        assertEquals("a < b", ToolCallText.visible("a < b"))
    }

    @Test fun `garbage never hangs the parser`() {
        for (t in listOf("<|tool_call>", "<|tool_call>call:", "<|tool_call>call:x{", "<|tool_call>call:x{]", "<|tool_call>call:x{a:]]]}", "```tool\n[", "<tool_call>{\"name\":{}}")) ToolCallText.parse(t, known)
    }
}
