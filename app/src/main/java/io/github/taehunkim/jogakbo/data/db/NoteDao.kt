package io.github.taehunkim.jogakbo.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface NoteDao {
    @Query("SELECT * FROM notes ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes WHERE id = :id")
    fun observe(id: Long): Flow<NoteEntity?>

    @Query("SELECT * FROM notes WHERE id = :id")
    suspend fun get(id: Long): NoteEntity?

    @Query("SELECT * FROM notes WHERE id IN (:ids)")
    suspend fun getAll(ids: List<Long>): List<NoteEntity>

    @Query("SELECT * FROM notes WHERE uuid = :uuid")
    suspend fun byUuid(uuid: String): NoteEntity?

    @Query("SELECT * FROM notes ORDER BY createdAt")
    suspend fun all(): List<NoteEntity>

    @Insert suspend fun insert(note: NoteEntity): Long
    @Update suspend fun update(note: NoteEntity)

    @Query("DELETE FROM notes WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT COUNT(*) FROM notes")
    suspend fun count(): Int

    // ---- background jobs -------------------------------------------------------------------------------------

    @Query("UPDATE notes SET summaryState = :state, summaryError = :error WHERE id = :id")
    suspend fun setSummaryState(id: Long, state: JobState, error: String? = null)

    @Query("UPDATE notes SET summary = :summary, summaryState = 'DONE', summaryError = NULL, summaryModel = :model, summaryEdited = 0, updatedAt = :now WHERE id = :id")
    suspend fun setSummary(id: Long, summary: String, model: String?, now: Long)

    @Query("SELECT * FROM summary_runs")
    fun observeSummaryRuns(): Flow<List<SummaryRun>>

    @Query("SELECT * FROM summary_runs WHERE noteId = :id")
    fun observeSummaryRun(id: Long): Flow<SummaryRun?>

    @Query("SELECT * FROM summary_runs WHERE noteId = :id")
    suspend fun summaryRun(id: Long): SummaryRun?

    @Insert
    suspend fun insertSummaryRun(run: SummaryRun)

    @Update
    suspend fun updateSummaryRun(run: SummaryRun)

    @Query("DELETE FROM summary_runs WHERE noteId = :id")
    suspend fun deleteSummaryRun(id: Long)

    @Query("SELECT * FROM summary_steps WHERE noteId = :id AND stepKey = :key")
    suspend fun summaryStep(id: Long, key: String): SummaryStepEntity?

    @Insert
    suspend fun insertSummaryStep(step: SummaryStepEntity)

    @Transaction
    suspend fun startSummaryRun(id: Long, generation: String): SummaryRun? {
        val note = get(id) ?: return null
        if (note.summaryState == JobState.DONE) return null
        return summaryRun(id) ?: SummaryRun(id, generation).also { insertSummaryRun(it) }
    }

    @Transaction
    suspend fun saveSummaryRun(expected: SummaryRun, run: SummaryRun, state: JobState, error: String? = null): Boolean {
        if (summaryRun(run.noteId) != expected) return false
        updateSummaryRun(run)
        setSummaryState(run.noteId, state, error)
        return true
    }

    @Transaction
    suspend fun saveSummaryStep(run: SummaryRun, key: String, text: String?): Boolean {
        val current = summaryRun(run.noteId) ?: return false
        if (current.generation != run.generation || current.pause != SummaryPause.NONE) return false
        insertSummaryStep(SummaryStepEntity(run.noteId, key, text))
        updateSummaryRun(run)
        return true
    }

    @Transaction
    suspend fun finishSummary(run: SummaryRun, text: String, model: String, now: Long): Boolean {
        val current = summaryRun(run.noteId) ?: return false
        if (current.generation != run.generation || current.pause != SummaryPause.NONE) return false
        setSummary(run.noteId, text, model, now)
        deleteSummaryRun(run.noteId)
        return true
    }

    @Transaction
    suspend fun restartSummary(id: Long, prompt: String?) {
        val note = get(id) ?: return
        deleteSummaryRun(id)
        update(note.copy(summaryPrompt = prompt?.trim()?.ifEmpty { null } ?: note.summaryPrompt,
            summaryState = JobState.QUEUED, summaryError = null))
    }

    @Transaction
    suspend fun replaceEditedSummary(note: NoteEntity) {
        deleteSummaryRun(note.id)
        update(note)
    }

    @Transaction
    suspend fun requeueSummary(id: Long, now: Long): Boolean {
        val run = summaryRun(id) ?: return false
        if (run.pause in setOf(SummaryPause.NONE, SummaryPause.CHANGED) || run.retryAt > now) return false
        updateSummaryRun(run.copy(pause = SummaryPause.NONE, retryAt = 0, retries = 0, autoResume = false))
        setSummaryState(id, JobState.QUEUED)
        return true
    }

    @Transaction
    suspend fun editSummaryInput(note: NoteEntity, generation: String) {
        val run = summaryRun(note.id)
        if (run != null) {
            updateSummaryRun(run.copy(generation = generation, pause = SummaryPause.CHANGED, autoResume = false, retryAt = 0))
        }
        update(if (run == null) note else note.copy(summaryState = JobState.DEFERRED, summaryError = null))
    }

    @Transaction
    suspend fun stopSummary(id: Long) {
        val run = summaryRun(id) ?: startSummaryRun(id, java.util.UUID.randomUUID().toString()) ?: return
        updateSummaryRun(run.copy(generation = java.util.UUID.randomUUID().toString(), pause = SummaryPause.STOPPED, autoResume = false))
        setSummaryState(id, JobState.DEFERRED)
    }

    @Query("UPDATE notes SET sourceState = :state, sourceError = :error WHERE id = :id")
    suspend fun setSourceState(id: Long, state: JobState, error: String? = null)

    /** Notes whose job was interrupted (process killed): picked up again at start. */
    @Query("SELECT id FROM notes WHERE summaryState IN ('QUEUED','RUNNING')")
    suspend fun pendingSummaries(): List<Long>

    /** Summaries waiting for their time whose original is ready. */
    @Query("SELECT id FROM notes WHERE summaryState = 'DEFERRED' AND id NOT IN (SELECT noteId FROM summary_runs WHERE pause != 'MODEL' OR signature IS NOT NULL) AND sourceState IN ('NONE','DONE','FAILED') ORDER BY updatedAt DESC")
    suspend fun deferredSummaries(): List<Long>

    /** Summaries that failed and have no text yet: "Summarize, index and tag now" tries them again. */
    @Query("SELECT id FROM notes WHERE summaryState = 'FAILED' AND summary IS NULL AND id NOT IN (SELECT noteId FROM summary_runs) AND sourceState IN ('NONE','DONE','FAILED') ORDER BY updatedAt DESC")
    suspend fun failedSummaries(): List<Long>

    @Query("SELECT noteId FROM summary_runs WHERE autoResume = 0 AND retryAt <= :now AND pause IN ('MODEL','ERROR','RETRY','BUSY','QUOTA')")
    suspend fun manuallyResumableSummaries(now: Long): List<Long>

    @Query("SELECT COUNT(*) FROM notes WHERE summaryState = 'DEFERRED' AND sourceState IN ('NONE','DONE','FAILED')")
    fun observeDeferredSummaries(): Flow<Int>

    @Query("SELECT id FROM notes WHERE sourceState IN ('QUEUED','RUNNING')")
    suspend fun pendingSources(): List<Long>

    // ---- cues ------------------------------------------------------------------------------------------------

    @Query("SELECT * FROM cues WHERE noteId = :noteId ORDER BY ordinal")
    fun observeCues(noteId: Long): Flow<List<CueEntity>>

    @Query("SELECT * FROM cues WHERE noteId = :noteId ORDER BY ordinal")
    suspend fun cues(noteId: Long): List<CueEntity>

    @Insert suspend fun insertCues(cues: List<CueEntity>)

    @Query("DELETE FROM cues WHERE noteId = :noteId")
    suspend fun deleteCues(noteId: Long)

    @Query("SELECT COALESCE(MAX(ordinal), -1) FROM cues WHERE noteId = :noteId")
    suspend fun lastCueOrdinal(noteId: Long): Int

    @Transaction
    suspend fun replaceCues(noteId: Long, cues: List<CueEntity>) {
        deleteCues(noteId)
        insertCues(cues.mapIndexed { i, c -> c.copy(id = 0, noteId = noteId, ordinal = i) })
    }

    // ---- embeddings ------------------------------------------------------------------------------------------

    /** Notes whose chunks are missing, older than the text, or made with another model or chunking. */
    @Query("SELECT id FROM notes WHERE sourceState IN ('NONE','DONE','FAILED') AND (embedKey IS NULL OR embedKey != :key OR embeddedAt IS NULL OR embeddedAt < updatedAt) ORDER BY updatedAt DESC")
    suspend fun needingEmbedding(key: String): List<Long>

    @Query("SELECT COUNT(*) FROM notes WHERE sourceState IN ('NONE','DONE','FAILED') AND (embedKey IS NULL OR embedKey != :key OR embeddedAt IS NULL OR embeddedAt < updatedAt)")
    fun observeNeedingEmbedding(key: String): Flow<Int>

    @Query("SELECT id FROM notes WHERE sourceState IN ('NONE','DONE','FAILED') AND (embedKey IS NULL OR embedKey != :key OR embeddedAt IS NULL OR embeddedAt < updatedAt)")
    fun observeNeedingEmbeddingIds(key: String): Flow<List<Long>>

    @Query("DELETE FROM chunks WHERE noteId = :noteId")
    suspend fun deleteChunks(noteId: Long)

    @Insert suspend fun insertChunks(chunks: List<ChunkEntity>)

    @Query("UPDATE notes SET embeddedAt = :at, embedKey = :key WHERE id = :id")
    suspend fun setEmbedded(id: Long, at: Long, key: String)

    @Transaction
    suspend fun replaceChunks(noteId: Long, chunks: List<ChunkEntity>, at: Long, key: String) {
        deleteChunks(noteId)
        insertChunks(chunks)
        setEmbedded(noteId, at, key)
    }

    @Query("SELECT id, noteId, embedding FROM chunks WHERE modelId = :modelId")
    suspend fun vectors(modelId: String): List<ChunkVector>

    @Query("SELECT * FROM chunks WHERE noteId = :noteId ORDER BY ordinal")
    suspend fun chunksOf(noteId: Long): List<ChunkEntity>

    @Query("SELECT * FROM chunks WHERE id IN (:ids)")
    suspend fun chunks(ids: List<Long>): List<ChunkEntity>

    /** Changes whenever chunks are added or removed (search caches the vectors by it). */
    @Query("SELECT COUNT(*) || ':' || COALESCE(MAX(id), 0) FROM chunks")
    suspend fun chunkStamp(): String

    // ---- keyword search and changes ------------------------------------------------------------------------

    @Query("SELECT * FROM notes WHERE title LIKE :pattern ESCAPE '\\' OR body LIKE :pattern ESCAPE '\\' OR summary LIKE :pattern ESCAPE '\\' ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun keywordCandidates(pattern: String, limit: Int): List<NoteEntity>

    /** For other apps: notes added or changed after [cursor] (an updatedAt time). */
    @Query("SELECT id, updatedAt FROM notes WHERE updatedAt > :cursor ORDER BY updatedAt LIMIT :limit")
    suspend fun changedAfter(cursor: Long, limit: Int): List<NoteChange>

    @Query("SELECT COALESCE(MAX(updatedAt), 0) FROM notes")
    suspend fun lastUpdate(): Long
}

data class NoteChange(val id: Long, val updatedAt: Long)
