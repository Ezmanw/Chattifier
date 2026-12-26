package com.ethan.localagent.agent

import kotlinx.serialization.Serializable

@Serializable
data class PlanStep(val text: String, val status: Status = Status.TODO) {
    @Serializable enum class Status { TODO, DOING, DONE }

    companion object {
        private val LINE = Regex("""^\s*(?:[-*•]|\d+[.)])?\s*(?:\[\s*([xX✓~>/-]?)\s*])?\s*(.+)$""")

        /** Reads a checklist: one step per line, `[x]` done, `[~]` in progress, `[ ]` still to do. */
        fun parse(raw: String): List<PlanStep> = raw.replace("\\n", "\n").lines().mapNotNull { line ->
            val m = LINE.find(line) ?: return@mapNotNull null
            val text = m.groupValues[2].trim()
            if (text.isEmpty()) return@mapNotNull null
            PlanStep(text, when (m.groupValues[1]) { "" -> Status.TODO; "x", "X", "✓" -> Status.DONE; else -> Status.DOING })
        }.take(30)

        fun render(steps: List<PlanStep>) = steps.joinToString("\n") {
            when (it.status) { Status.DONE -> "[x] "; Status.DOING -> "[~] "; Status.TODO -> "[ ] " } + it.text
        }
    }
}

/**
 * What the agent has done so far, kept outside the model. Phone models have a small context, so on
 * a long task we regularly start a fresh conversation and hand it [brief] instead of the whole
 * transcript. That's what lets a job run past the model's own memory.
 */
class WorkLog(private val task: String) {
    private val files = linkedMapOf<String, String>()
    private val actions = ArrayDeque<String>()
    private val notes = mutableListOf<String>()
    private var lastCall: String? = null

    /** How many times in a row the model has made exactly this call. */
    var repeats = 0
        private set

    fun note(text: String) { notes += text }

    fun record(name: String, args: Map<String, Any?>, summary: String, ok: Boolean) {
        val key = "$name$args"
        repeats = if (key == lastCall) repeats + 1 else 1
        lastCall = key
        if (ok && name in setOf("write_file", "append_file", "edit_file")) {
            args["path"]?.toString()?.let { files.remove(it); files[it] = if (name == "edit_file") "edited" else "written" }
        }
        actions.addLast(if (ok) summary else "$summary (failed)")
        while (actions.size > 12) actions.removeFirst()
    }

    fun brief(plan: List<PlanStep>, latest: String, maxChars: Int): String {
        val head = buildString {
            append("You are partway through a task. Your earlier messages were cleared to save memory; this is everything you need.\n\nTask: ")
            append(task.take(maxChars / 4))
            if (notes.isNotEmpty()) append("\n\nThe user added:\n").append(notes.takeLast(4).joinToString("\n") { "- ${it.take(300)}" })
            if (plan.isNotEmpty()) append("\n\nPlan:\n").append(PlanStep.render(plan).take(maxChars / 4))
            if (files.isNotEmpty()) append("\n\nFiles you changed (read one before editing it):\n").append(files.entries.toList().takeLast(25).joinToString("\n") { "- ${it.key} (${it.value})" }.take(maxChars / 5))
            if (actions.isNotEmpty()) append("\n\nLast steps:\n").append(actions.takeLast(6).joinToString("\n") { "- ${it.take(120)}" })
        }
        val tail = "\n\nCarry on with the next unfinished step. Don't redo finished work."
        val room = (maxChars - head.length - tail.length - 20).coerceAtLeast(0)
        val recent = if (latest.isBlank() || room < 80) "" else "\n\nLatest result:\n" + clip(latest, room)
        return head + recent + tail
    }

    companion object {
        /** Keeps the start and the end: errors usually sit at the bottom of a log. */
        fun clip(s: String, max: Int): String {
            if (s.length <= max) return s
            val gap = "\n… ${s.length - max} characters skipped …\n"
            val room = (max - gap.length).coerceAtLeast(0)
            val head = room * 2 / 3
            return s.take(head) + gap + s.takeLast(room - head)
        }

        /** Rough token count. Code runs at about three characters per token. */
        fun tokens(s: String) = s.length / 3 + 4
    }
}

/** Decides whether a reply without tool calls really ends the task, or the model just stopped early. */
object Momentum {
    private const val MAX_NUDGES = 3
    private val FENCE = Regex("```[^\\n]*\\n(.*?)(?:```|\\z)", RegexOption.DOT_MATCHES_ALL)

    fun longestCodeBlock(text: String): Int = FENCE.findAll(text).maxOfOrNull { it.groupValues[1].trimEnd().lines().size } ?: 0

    /** A message that gets the model moving again, or null if it's fine to finish here. */
    fun nudge(reply: String, plan: List<PlanStep>, nudgesSoFar: Int, wroteFiles: Boolean): String? {
        if (nudgesSoFar >= MAX_NUDGES) return null
        val left = plan.filter { it.status != PlanStep.Status.DONE }
        return when {
            reply.isBlank() -> "Your reply was empty. Carry on with the next step by calling a tool, or say what you finished."
            // A real question for the user has to be allowed to stop the work.
            reply.trimEnd().endsWith("?") -> null
            !wroteFiles && nudgesSoFar == 0 && longestCodeBlock(reply) >= 12 ->
                "You put code in the chat. If it belongs in the project, save it with write_file now. If the user only asked to see it, reply with one short sentence and stop."
            left.isNotEmpty() -> "The plan isn't finished. Still to do:\n" + left.take(8).joinToString("\n") { "- ${it.text}" } +
                "\nStart the next one now by calling a tool. If a step is already done, mark it with update_plan."
            else -> null
        }
    }
}
