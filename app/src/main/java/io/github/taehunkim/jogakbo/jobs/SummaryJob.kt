package io.github.taehunkim.jogakbo.jobs

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import io.github.taehunkim.jogakbo.R
import io.github.taehunkim.jogakbo.audio.Cue
import io.github.taehunkim.jogakbo.data.db.JobState
import io.github.taehunkim.jogakbo.data.db.NoteDao
import io.github.taehunkim.jogakbo.data.db.NoteEntity
import io.github.taehunkim.jogakbo.data.db.NoteKind
import io.github.taehunkim.jogakbo.data.db.SummaryPause
import io.github.taehunkim.jogakbo.data.db.SummaryRun
import io.github.taehunkim.jogakbo.ml.HostState
import io.github.taehunkim.jogakbo.ml.TextModel
import io.github.taehunkim.jogakbo.summary.EmptySummaryAnswer
import io.github.taehunkim.jogakbo.summary.SummaryCheckpoint
import io.github.taehunkim.jogakbo.summary.SummaryProgress
import io.github.taehunkim.jogakbo.summary.SummaryStep
import io.github.taehunkim.ondolsaem.sdk.OndolSaem
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.security.MessageDigest
import java.util.UUID
import io.github.taehunkim.jogakbo.data.prefs.SettingsStore
import io.github.taehunkim.jogakbo.ml.ModelHost
import io.github.taehunkim.jogakbo.notes.Bodies
import io.github.taehunkim.jogakbo.notes.NoteJobs
import io.github.taehunkim.jogakbo.summary.SummaryRequest
import io.github.taehunkim.jogakbo.summary.Summarizer
import io.github.taehunkim.ondolsaem.sdk.HostCallException
import io.github.taehunkim.ondolsaem.sdk.HostUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.util.Locale

/** Makes a note's summary with OndolSaem's language model. */
class SummaryJob(
    private val context: Context,
    private val dao: NoteDao,
    private val models: ModelHost,
    private val settings: SettingsStore,
    private val jobs: NoteJobs,
    private val clock: () -> Long = System::currentTimeMillis,
    private val visible: () -> Boolean = { true },
    private val awaitBackground: suspend () -> Unit = { awaitCancellation() },
) {
    /**
     * Returns false when a bulk pass should stop asking the model for more notes.
     * Automatic resume is scheduled separately so a waiting summary releases the model and processing lock.
     */
    suspend fun run(
        noteId: Long,
        keepWaiting: Boolean = false,
        allowManual: Boolean = false,
        wakeGeneration: String? = null,
        wakeAt: Long = 0,
        progress: suspend (SummaryProgress) -> Unit = {},
    ): Boolean {
        var existing = dao.summaryRun(noteId)
        if (wakeGeneration != null && (existing?.generation != wakeGeneration ||
                (existing.retryAt != wakeAt && dao.get(noteId)?.summaryState != JobState.RUNNING))) return true
        if (allowManual && existing?.pause in MANUALLY_RESUMABLE && existing?.autoResume == false) {
            if (!dao.requeueSummary(noteId, clock())) return true
            existing = dao.summaryRun(noteId)
        }
        val run = existing ?: dao.startSummaryRun(noteId, UUID.randomUUID().toString()) ?: return true
        if (run.pause != SummaryPause.NONE) {
            val waitingForModel = keepWaiting && run.pause == SummaryPause.MODEL && run.signature == null
            if ((!run.autoResume && !waitingForModel) || run.retryAt > clock()) return true
            if (run.pause == SummaryPause.FOREGROUND && !visible()) return true
        }
        val note = dao.get(noteId) ?: return true
        return Session(run, note, keepWaiting, progress).execute()
    }

    private inner class Session(
        var run: SummaryRun,
        val note: NoteEntity,
        val keepWaiting: Boolean,
        val progress: suspend (SummaryProgress) -> Unit,
    ) {
        private suspend fun update(next: SummaryRun, state: JobState, message: String? = null) {
            if (!dao.saveSummaryRun(run, next, state, message)) throw Superseded()
            run = next
        }

        suspend fun execute(): Boolean = try {
            process()
        } catch (e: Superseded) {
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            try {
                interrupted(e)
            } catch (_: Superseded) {
                true
            }
        }

        private suspend fun process(): Boolean {
            val noteId = note.id
            val text = input(note, dao.cues(noteId).map { Cue(it.startMs, it.endMs, it.text) })
            if (text.replace(Regex("\\s+"), "").length < MIN_CHARS) {
                return pause(SummaryPause.ERROR, context.getString(R.string.summary_too_short))
            }
            val nano = if (models.textOverride != null) run.nano else
                models.refresh().model(OndolSaem.Categories.LLM)?.id == NANO_ID
            update(run.copy(nano = nano, pause = SummaryPause.NONE, retryAt = 0, autoResume = false), JobState.RUNNING)
            requireForeground(nano)
            val lease = withTimeoutOrNull(CALL_TIMEOUT) { models.text() ?: throw MissingModel() } ?: throw ModelTimeout()
            lease.use { modelLease ->
                val model = modelLease.value
                val usesNano = model.modelId == NANO_ID
                requireForeground(usesNano)
                val req = SummaryRequest(note.kind, note.title, text, note.summaryPrompt,
                    settings.systemPrompt.first(), settings.summaryLanguage.first(), appLanguage())
                val signature = fingerprint(req, model)
                if (run.signature != null && run.signature != signature) {
                    return pause(SummaryPause.CHANGED)
                }
                update(run.copy(signature = signature, nano = usesNano), JobState.RUNNING)
                if (run.total > 0) progress(run.progress)
                val checkpoint = object : SummaryCheckpoint {
                    override suspend fun load(key: String): SummaryStep? =
                        dao.summaryStep(noteId, key)?.let { SummaryStep(it.answer) }

                    override suspend fun save(key: String, step: SummaryStep, progress: SummaryProgress?) {
                        val next = if (step.split) run else {
                            (progress?.let(run::withProgress) ?: run).copy(retries = 0, quotaRetried = false)
                        }
                        if (!dao.saveSummaryStep(next, key, step.text)) throw Superseded()
                        run = next
                    }
                }
                val safeModel = object : TextModel by model {
                    override suspend fun generate(system: String, user: String, onToken: (String) -> Unit): String {
                        requireForeground(usesNano)
                        if (models.textOverride == null && !models.isCurrentTextModel(model)) throw ModelChanged()
                        return withTimeoutOrNull(CALL_TIMEOUT) {
                            if (usesNano) nanoCall { model.generate(system, user, onToken) }
                            else model.generate(system, user, onToken)
                        } ?: throw ModelTimeout()
                    }
                }
                val summary = Summarizer(safeModel).summarize(req, checkpoint) {
                    if (it != run.progress) update(run.withProgress(it), JobState.RUNNING)
                    progress(it)
                }
                if (dao.finishSummary(run, summary, model.modelId, clock())) jobs.noteChanged()
            }
            return true
        }

        private suspend fun nanoCall(generate: suspend () -> String): String = coroutineScope {
            requireForeground(true)
            val response = async { generate() }
            val background = async { awaitBackground() }
            try {
                select {
                    response.onAwait { it }
                    background.onAwait { throw ForegroundRequired() }
                }
            } finally {
                background.cancel()
                response.cancel()
            }
        }

        private fun requireForeground(nano: Boolean) {
            if (nano && !visible()) throw ForegroundRequired()
        }

        private suspend fun interrupted(e: Exception): Boolean {
            val host = e as? HostCallException
            return when {
                e is ForegroundRequired || host?.code == OndolSaem.Errors.MODEL_FOREGROUND_REQUIRED ->
                    pause(SummaryPause.FOREGROUND, auto = true)
                host?.code == OndolSaem.Errors.MODEL_QUOTA -> pause(
                    SummaryPause.QUOTA, delay = host.retryDelayMillis.takeIf { it > 0 } ?: HOUR,
                    auto = !run.quotaRetried, quotaRetried = true,
                )
                host?.code == OndolSaem.Errors.MODEL_BUSY ->
                    retry(SummaryPause.BUSY, host.retryDelayMillis)
                e is MissingModel && models.textOverride == null && models.state.value.status == HostState.Status.UNREACHABLE ->
                    retry(SummaryPause.RETRY)
                e is MissingModel || host?.code == OndolSaem.Errors.MODEL_NOT_READY ||
                    e is HostUnavailableException && e.reason != HostUnavailableException.Reason.NO_ANSWER ->
                    pause(SummaryPause.MODEL, context.getString(R.string.summary_no_model), blocked = true)
                e is ModelChanged -> pause(SummaryPause.CHANGED)
                e is HostUnavailableException || e is EmptySummaryAnswer || e is ModelTimeout ||
                    host?.code == OndolSaem.Errors.CANCELLED ||
                    (!run.nano && host?.code == OndolSaem.Errors.MODEL_FAILED) ->
                    retry(SummaryPause.RETRY, message = e.message)
                else -> pause(SummaryPause.ERROR, e.message ?: e.javaClass.simpleName)
            }
        }

        private suspend fun retry(reason: SummaryPause, delay: Long = 0, message: String? = null): Boolean {
            val auto = run.retries < MAX_RETRIES
            val wait = delay.takeIf { it > 0 } ?: if (auto) (30_000L shl run.retries) else 0
            return pause(reason, message, delay = wait, auto = auto, retries = run.retries + 1)
        }

        private suspend fun pause(
            reason: SummaryPause,
            message: String? = null,
            delay: Long = 0,
            auto: Boolean = false,
            retries: Int = run.retries,
            quotaRetried: Boolean = run.quotaRetried,
            blocked: Boolean = false,
        ): Boolean {
            val now = clock()
            val retryAt = if (delay > 0) now + delay.coerceAtMost(Long.MAX_VALUE - now) else 0
            val next = run.copy(pause = reason, retryAt = retryAt, autoResume = auto, retries = retries,
                quotaRetried = quotaRetried)
            val state = when {
                auto || blocked && keepWaiting || reason == SummaryPause.CHANGED -> JobState.DEFERRED
                else -> JobState.FAILED
            }
            update(next, state, message)
            if (auto && retryAt > 0) jobs.scheduleSummaryResume(note.id, next.generation, retryAt)
            return !(blocked && keepWaiting) && reason !in setOf(SummaryPause.QUOTA, SummaryPause.BUSY, SummaryPause.FOREGROUND)
        }
    }

    private class Superseded : Exception()
    private class MissingModel : Exception()
    private class ForegroundRequired : Exception()
    private class ModelChanged : Exception()
    private class ModelTimeout : Exception("Model request timed out")

    companion object {
        const val MIN_CHARS = 40
        const val NANO_ID = "chat-gemini-nano"
        private val MANUALLY_RESUMABLE = setOf(SummaryPause.MODEL, SummaryPause.ERROR, SummaryPause.RETRY,
            SummaryPause.BUSY, SummaryPause.QUOTA)
        private const val MAX_RETRIES = 5
        private const val HOUR = 3_600_000L
        private const val CALL_TIMEOUT = 300_000L

        private fun fingerprint(req: SummaryRequest, model: TextModel): String {
            val hash = MessageDigest.getInstance("SHA-256")
            val fields = listOf("1", req.kind.name, req.title, req.text, req.notePrompt.orEmpty(), req.globalPrompt,
                req.language.name, req.appLanguage, model.modelId, model.modelVersion.toString(), model.contextTokens.toString())
            for (field in fields) {
                hash.update("${field.length}:".toByteArray())
                hash.update(field.toByteArray())
            }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }

        /** What the model reads: the original, or for transcripts the plain lines (no times). */
        fun input(note: NoteEntity, cues: List<Cue>): String = when (note.kind) {
            NoteKind.MEMO, NoteKind.LINK, NoteKind.DOCUMENT, NoteKind.IMAGE -> note.body
            NoteKind.YOUTUBE -> {
                val desc = runCatching { JSONObject(note.sourceMeta ?: "{}").optString("description") }.getOrDefault("")
                listOf(desc.trim(), Bodies.transcriptText(cues)).filter { it.isNotEmpty() }.joinToString("\n\n").ifEmpty { note.body }
            }
            NoteKind.AUDIO -> Bodies.transcriptText(cues).ifEmpty { note.body }
        }

        /** The app's language (per-app setting, else the phone's) in English, e.g. "Korean". */
        fun appLanguage(): String {
            val locale = AppCompatDelegate.getApplicationLocales().get(0) ?: Locale.getDefault()
            return locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { "English" }
        }
    }
}
