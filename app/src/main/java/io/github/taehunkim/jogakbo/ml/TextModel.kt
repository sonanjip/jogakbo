package io.github.taehunkim.jogakbo.ml

import io.github.taehunkim.ondolsaem.sdk.HostCallException
import io.github.taehunkim.ondolsaem.sdk.OndolSaem

/** A language model that writes one answer to one prompt (no history, no tools): what summaries need. */
interface TextModel {
    val modelId: String
    val modelVersion: Int get() = 0

    /** Tokens of prompt + answer the model takes (OndolSaem's setting). */
    val contextTokens: Int

    /** Writes the answer; [onToken] sees it as it streams. Fails with an exception on model errors. */
    suspend fun generate(system: String, user: String, onToken: (String) -> Unit = {}): String
}

/** Recognizes both typed size errors and the wording used by older hosts. */
fun Throwable.isTooLong(): Boolean = generateSequence(this) { it.cause }.any {
    if (it is HostCallException) {
        it.code == OndolSaem.Errors.INPUT_TOO_LONG ||
            (it.code == OndolSaem.Errors.BAD_INPUT && legacyInputLimit(it.message))
    } else legacyInputLimit(it.message)
}

private fun legacyInputLimit(message: String?): Boolean {
    val text = message?.lowercase().orEmpty()
    return "exceed" in text && listOf("input", "context", "token", "prompt").any { it in text }
}
