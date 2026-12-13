package io.github.taehunkim.jogakbo.summary

/** The current stage. Later stages are sized once the preceding outputs are available. */
data class SummaryProgress(val depth: Int, val final: Boolean, val done: Int, val total: Int)

/** A null answer records an input too large for this call. Its children are processed separately. */
data class SummaryStep(val text: String?) {
    val split get() = text == null
}

interface SummaryCheckpoint {
    suspend fun load(key: String): SummaryStep?
    suspend fun save(key: String, step: SummaryStep, progress: SummaryProgress?)
}

internal class MemorySummaryCheckpoint : SummaryCheckpoint {
    private val steps = mutableMapOf<String, SummaryStep>()
    override suspend fun load(key: String) = steps[key]
    override suspend fun save(key: String, step: SummaryStep, progress: SummaryProgress?) {
        steps[key] = step
    }
}

class EmptySummaryAnswer : IllegalStateException("Empty model answer")
