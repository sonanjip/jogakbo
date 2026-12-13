package io.github.taehunkim.jogakbo.jobs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import io.github.taehunkim.jogakbo.JogakboApp
import kotlinx.coroutines.launch
import java.util.UUID

/** Persists a user stop before cancelling the worker from its notification. */
class StopSummaryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val noteId = intent.getLongExtra(NoteWorker.KEY_NOTE, 0)
        val workId = intent.getStringExtra(EXTRA_WORK_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (noteId <= 0 || workId == null) return
        val pending = goAsync()
        val container = (context.applicationContext as JogakboApp).container
        container.appScope.launch {
            try {
                val wm = WorkManager.getInstance(context)
                // An action from an older notification must not pause a newer run.
                val work = wm.getWorkInfoById(workId).get()
                val isNoteSummary = work != null && NoteWorker.operationTag(NoteWorker.JOB_SUMMARY) in work.tags
                val isBulkSummary = work?.progress?.let {
                    it.getString(io.github.taehunkim.jogakbo.index.EmbedWorker.PROGRESS_STAGE) ==
                        io.github.taehunkim.jogakbo.index.EmbedWorker.STAGE_SUMMARY &&
                        it.getLong(io.github.taehunkim.jogakbo.index.EmbedWorker.PROGRESS_NOTE_ID, 0) == noteId
                } == true
                if (work?.state == androidx.work.WorkInfo.State.RUNNING && (isNoteSummary || isBulkSummary)) {
                    container.db.noteDao().stopSummary(noteId)
                    wm.cancelWorkById(workId)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_WORK_ID = "summaryWorkId"
    }
}
