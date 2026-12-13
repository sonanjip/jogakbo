package io.github.taehunkim.jogakbo.summary

import io.github.taehunkim.jogakbo.data.db.NoteKind
import io.github.taehunkim.jogakbo.data.prefs.SummaryLanguage
import io.github.taehunkim.jogakbo.ml.TextModel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SummarizerTest {
    private class FakeModel(override val contextTokens: Int, val tooLongAbove: Int = Int.MAX_VALUE) : TextModel {
        override val modelId = "fake"
        val calls = ArrayList<Pair<String, String>>()
        override suspend fun generate(system: String, user: String, onToken: (String) -> Unit): String {
            if (Tokens.estimate(system + user) > tooLongAbove) throw IllegalStateException("input exceeds the maximum")
            calls += system to user
            return if (system.contains("take notes on part")) "- note ${calls.size}" else "```markdown\nSummary of ${user.length} chars\n```"
        }
    }

    private fun req(text: String, prompt: String? = null) =
        SummaryRequest(NoteKind.LINK, "Title", text, notePrompt = prompt, globalPrompt = "Be brief.", language = SummaryLanguage.APP, appLanguage = "Korean")

    @Test fun shortTextIsOneCall() = runTest {
        val m = FakeModel(4096)
        val out = Summarizer(m).summarize(req("Hello world. ".repeat(50), "Focus on X"))
        assertEquals(1, m.calls.size)
        assertTrue(out.startsWith("Summary of")) // code fence removed
        val (system, user) = m.calls[0]
        assertTrue(user.startsWith("Instructions for this summary:\nFocus on X"))
        assertTrue(system.contains("Be brief.") && system.indexOf("Be brief.") < system.indexOf("in Korean"))
        assertTrue(user.endsWith("(Write the summary in Korean.)"))
        assertTrue(system.contains("Markdown"))
    }

    @Test fun longTextIsSummarizedInParts() = runTest {
        val m = FakeModel(2048)
        val text = (1..400).joinToString("\n\n") { "Paragraph $it has some words in it, quite a few of them really." }
        Summarizer(m).summarize(req(text, "Focus on X"))
        val parts = m.calls.count { it.first.contains("take notes on part") }
        assertTrue("parts: $parts", parts >= 3)
        // every call fits the window
        m.calls.forEach { (s, u) -> assertTrue(Tokens.estimate(s + u) < 2048) }
        // the note's instruction goes to the final summary only
        assertFalse(m.calls.filter { it.first.contains("take notes on part") }.any { it.second.contains("Focus on X") })
        val last = m.calls.last()
        assertTrue(last.first.contains("notes on its parts") && last.second.contains("Focus on X"))
    }

    private val pages = (1..300).joinToString("\n\n") { "## Page $it\n\nPage $it talks about topic $it and has a handful of ordinary sentences. More words follow here." }

    @Test fun sectionsStayWholeInTheParts() {
        val parts = Tokens.split(pages, 600)
        assertTrue(parts.size > 5)
        // every part starts at a page heading and no page is cut in two
        parts.forEach { assertTrue(it.startsWith("## Page ")) }
        assertEquals(300, parts.sumOf { p -> Regex("## Page ").findAll(p).count() })
        val last = Regex("## Page (\\d+)").findAll(parts.first()).last().groupValues[1]
        assertEquals("Page 1" to "Page $last", Tokens.sectionRange(parts.first()))
    }

    @Test fun aLongDocumentIsSummarizedAsAPyramidWithPageRanges() = runTest {
        val m = FakeModel(2048)
        val out = Summarizer(m).summarize(req(pages).copy(kind = NoteKind.DOCUMENT))
        assertTrue(out.isNotBlank())
        m.calls.forEach { (s, u) -> assertTrue("a call of ${Tokens.estimate(s + u)} tokens", Tokens.estimate(s + u) < 2048) }
        val mapCalls = m.calls.count { it.first.contains("take notes on part") }
        assertTrue("map calls: $mapCalls", mapCalls >= 8)
        // the final call reads notes that still say which pages they cover
        val last = m.calls.last()
        assertTrue(last.first.contains("notes on its parts"))
        assertTrue(last.second.contains("## Part 1"))
        // the first reduce level got "(Page a – Page b)" labels
        assertTrue(m.calls.any { it.second.contains(Regex("## Part 1 \\(Page 1 – Page \\d+\\)")) })
    }

    @Test fun overflowSplitsOnlyTheFailedPartAndFinalRetryReusesItsResults() = runTest {
        val inputs = mutableListOf<String>()
        var splitOnce = false
        var interruptFinal = true
        val model = object : TextModel {
            override val contextTokens = 2048
            override val modelId = "local"
            override suspend fun generate(system: String, user: String, onToken: (String) -> Unit): String {
                inputs += user
                if (system.contains("take notes on part 2 of") && !splitOnce) {
                    splitOnce = true
                    error("input exceeds the context window")
                }
                if (system.contains("notes on its parts") && interruptFinal) error("Disconnected")
                return "- Detail."
            }
        }
        val checkpoint = MemorySummaryCheckpoint()
        val request = req(pages).copy(kind = NoteKind.DOCUMENT)
        try {
            Summarizer(model).summarize(request, checkpoint) {}
            org.junit.Assert.fail("Expected a failure during final synthesis")
        } catch (e: IllegalStateException) {
            assertEquals("Disconnected", e.message)
        }
        assertTrue(splitOnce)
        assertEquals(1, inputs.count { it == inputs.first() })
        assertTrue(checkpoint.load("0:1/0")?.text?.isNotBlank() == true)
        assertTrue(checkpoint.load("0:1/1")?.text?.isNotBlank() == true)
        val finalPrompt = inputs.last()
        val firstAttemptCalls = inputs.size
        interruptFinal = false
        assertEquals("- Detail.", Summarizer(model).summarize(request, checkpoint) {})
        assertEquals(firstAttemptCalls + 1, inputs.size)
        assertEquals(finalPrompt, inputs.last())
    }

    @Test fun aNonShrinkingSummaryFailsInsteadOfDroppingTheRest() = runTest {
        val expanding = object : TextModel {
            override val contextTokens = 2048
            override val modelId = "non-shrinking"
            override suspend fun generate(system: String, user: String, onToken: (String) -> Unit) = "No compression. ".repeat(400)
        }
        try {
            Summarizer(expanding).summarize(req(pages).copy(kind = NoteKind.DOCUMENT))
            org.junit.Assert.fail("The summarizer silently discarded part of the document")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("safety limit") || e.message.orEmpty().contains("did not shrink"))
        }
    }

    @Test fun retriesSmallerWhenTheModelSaysTooLong() = runTest {
        val m = FakeModel(4096, tooLongAbove = 1500)
        val text = (1..120).joinToString("\n\n") { "Sentence number $it is here with words." }
        val out = Summarizer(m).summarize(req(text))
        assertTrue(out.isNotBlank())
    }

    @Test fun originalLanguageLine() {
        val en = req("Plain English text here.").copy(language = SummaryLanguage.ORIGINAL)
        assertTrue(PromptBuilder.system(en).endsWith("Write in the same language as the text (if it mixes languages, use the main one)."))
        val ko = req("# 제주 여행 계획\n- 금요일 오전 9시 김포공항 출발, Gimpo").copy(language = SummaryLanguage.ORIGINAL)
        assertTrue(PromptBuilder.system(ko).endsWith("Write the whole summary in Korean, the language of the text, including the first sentence."))
        assertTrue(PromptBuilder.user(ko, ko.text).endsWith("(Write the summary in Korean.)"))
        assertEquals("Japanese", PromptBuilder.detectLanguage("今日はいい天気ですね"))
        assertEquals("Chinese", PromptBuilder.detectLanguage("今天天气很好"))
    }

    @Test fun koreanCountsAsMoreTokens() {
        assertTrue(Tokens.estimate("안녕하세요 반갑습니다") > Tokens.estimate("hello there"))
        val parts = Tokens.split("가".repeat(1000), 300)
        assertTrue(parts.all { Tokens.estimate(it) <= 300 })
        assertEquals(1000, parts.sumOf { it.length })
    }

    @Test fun cleanStripsCodeFencesAndThinking() {
        assertEquals("Summary text", Summarizer.clean("```markdown\nSummary text\n```"))
        assertEquals("Summary text", Summarizer.clean("<think>\nThinking about the text...\n</think>\n\nSummary text"))
        assertEquals("", Summarizer.clean("<think>\nUnclosed thinking block"))
        assertEquals("Gist: important topic.\n- Point 1", Summarizer.clean("<think>Analysis: ...</think>Gist: important topic.\n- Point 1"))
    }
}
