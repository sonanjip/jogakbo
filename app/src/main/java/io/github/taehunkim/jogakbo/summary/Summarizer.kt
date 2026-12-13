package io.github.taehunkim.jogakbo.summary

import io.github.taehunkim.jogakbo.ml.TextModel
import io.github.taehunkim.jogakbo.ml.isTooLong

/**
 * Summarizes text of any length with a model whose window is [TextModel.contextTokens]. Text that fits is
 * summarized in one call; longer text is cut into parts that fit, each part becomes notes, and the notes are
 * summarized (again in parts if they are still too long).
 */
class Summarizer(private val model: TextModel) {
    fun interface Progress { fun update(done: Int, total: Int) }

    suspend fun summarize(req: SummaryRequest, progress: Progress = Progress { _, _ -> }): String =
        summarize(req, MemorySummaryCheckpoint()) { value -> progress.update(value.done, value.total) }

    suspend fun summarize(
        req: SummaryRequest,
        checkpoint: SummaryCheckpoint,
        progress: suspend (SummaryProgress) -> Unit,
    ): String = Run(checkpoint, progress).level(req, 0)

    /** Input tokens one call may use with [system] and the note's instruction. */
    fun budget(req: SummaryRequest, system: String): Int {
        val fixed = Tokens.estimate(system) + Tokens.estimate(PromptBuilder.user(req, "")) + TEMPLATE_TOKENS
        val answer = minOf(ANSWER_TOKENS, model.contextTokens / 4)
        return maxOf(MIN_PART_TOKENS, model.contextTokens - fixed - answer)
    }

    private inner class Run(
        val checkpoint: SummaryCheckpoint,
        val progress: suspend (SummaryProgress) -> Unit,
    ) {
        var calls = 0

        suspend fun level(req: SummaryRequest, depth: Int): String {
            val system = PromptBuilder.system(req, fromPartNotes = depth > 0)
            val finalKey = "$depth:final"
            val limit = budget(req, system)
            val fits = Tokens.estimate(req.text) <= limit
            if (fits && checkpoint.load(finalKey)?.split != true) {
                generate(finalKey, system, PromptBuilder.user(req, req.text),
                    SummaryProgress(depth, final = true, 1, 1))?.let { return it }
            }

            check(depth < MAX_DEPTH) { "Document summary did not shrink enough. Summarize smaller sections separately." }
            val partReq = req.copy(notePrompt = null)
            val partBudget = budget(partReq, PromptBuilder.partSystem(req, 99, 99))
            val parts = Tokens.split(req.text, if (fits) minOf(partBudget, limit, half(req.text)) else partBudget)
            val notes = ArrayList<String>()
            for ((i, part) in parts.withIndex()) {
                val stage = SummaryProgress(depth, final = false, i, parts.size)
                val done = stage.copy(done = i + 1)
                val result = part("$depth:$i", req, part, i + 1, parts.size, done)
                val label = Tokens.sectionRange(part)?.let { (a, b) -> if (a == b) " ($a)" else " ($a – $b)" }.orEmpty()
                notes += "## Part ${i + 1}$label\n$result"
            }
            return level(req.copy(text = notes.joinToString("\n\n")), depth + 1)
        }

        private suspend fun part(
            key: String, req: SummaryRequest, text: String, index: Int, total: Int, done: SummaryProgress?,
            splitDepth: Int = 0, start: SummaryProgress? = done?.copy(done = done.done - 1),
        ): String {
            val system = PromptBuilder.partSystem(req, index, total)
            val user = PromptBuilder.user(req.copy(notePrompt = null), text)
            generate(key, system, user, done, start)?.let { return it }

            val pieces = Tokens.split(text, half(text))
            check(splitDepth < MAX_DEPTH && pieces.size > 1) {
                "The model cannot fit this part. Use a larger model window or shorten the instructions."
            }
            return pieces.mapIndexed { i, piece ->
                val completed = if (i == pieces.lastIndex) done else null
                part("$key/$i", req, piece, i + 1, pieces.size, completed, splitDepth + 1, start)
            }.joinToString("\n")
        }

        private suspend fun generate(
            key: String, system: String, user: String, done: SummaryProgress?,
            start: SummaryProgress? = done?.copy(done = done.done - 1),
        ): String? {
            check(++calls <= MAX_CALLS) { "Document summary reached the safety limit of $MAX_CALLS calls. Summarize smaller sections separately." }
            checkpoint.load(key)?.let { return it.text }
            start?.let { progress(it) }
            val answer = try {
                clean(model.generate(system, user))
            } catch (e: Exception) {
                if (!e.isTooLong()) throw e
                checkpoint.save(key, SummaryStep(null), null)
                return null
            }
            if (answer.isBlank()) throw EmptySummaryAnswer()
            checkpoint.save(key, SummaryStep(answer), done)
            done?.let { progress(it) }
            return answer
        }

        private fun half(text: String) = (Tokens.estimate(text) / 2).coerceAtLeast(1)
    }

    companion object {
        const val ANSWER_TOKENS = 900
        const val TEMPLATE_TOKENS = 64
        const val MIN_PART_TOKENS = 300
        /** Levels of notes on notes. A 500-page document at a 4K window needs about four; the last level only cuts if it must. */
        const val MAX_DEPTH = 6
        const val MAX_CALLS = 256

        /** Drops a code fence around the whole answer, reasoning blocks, and the model's own lead-ins. */
        fun clean(s: String): String {
            var t = s.trim()
            t = Regex("<think>[\\s\\S]*?</think>").replace(t, "").trim()
            t = Regex("^<think>[\\s\\S]*$").replace(t, "").trim()
            val fence = Regex("^```[a-zA-Z]*\\s*\\n([\\s\\S]*?)\\n?```$")
            fence.find(t)?.let { t = it.groupValues[1].trim() }
            return t
        }
    }
}
