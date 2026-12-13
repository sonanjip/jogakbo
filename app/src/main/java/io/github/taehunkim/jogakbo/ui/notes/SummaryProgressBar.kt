package io.github.taehunkim.jogakbo.ui.notes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import io.github.taehunkim.jogakbo.R
import io.github.taehunkim.jogakbo.data.db.SummaryPause
import io.github.taehunkim.jogakbo.data.db.SummaryRun
import io.github.taehunkim.jogakbo.jobs.summaryProgressText

@Composable
internal fun SummaryProgressBar(run: SummaryRun, busy: Boolean) {
    val track = Modifier.fillMaxWidth().testTag("summary_progress")
    if (run.total > 0) {
        val label = if (run.final && !busy) stringResource(R.string.summary_progress_final_pending)
            else summaryProgressText(LocalContext.current, run.progress)
        Text(label, style = MaterialTheme.typography.bodySmall)
        if (run.final && busy) LinearProgressIndicator(track)
        else LinearProgressIndicator(progress = { run.done.toFloat() / run.total }, modifier = track)
    } else if (busy) {
        LinearProgressIndicator(track)
    }
    val reason = when (run.pause) {
        SummaryPause.NONE -> null
        SummaryPause.RETRY -> R.string.summary_pause_retry
        SummaryPause.BUSY -> R.string.summary_pause_busy
        SummaryPause.QUOTA -> R.string.summary_pause_quota
        SummaryPause.FOREGROUND -> R.string.summary_pause_foreground
        SummaryPause.MODEL -> R.string.summary_pause_model
        SummaryPause.CHANGED -> R.string.summary_pause_changed
        SummaryPause.STOPPED -> R.string.summary_pause_stopped
        SummaryPause.ERROR -> R.string.summary_pause_error
    }
    if (reason != null) Text(stringResource(reason), style = MaterialTheme.typography.bodySmall)
}
