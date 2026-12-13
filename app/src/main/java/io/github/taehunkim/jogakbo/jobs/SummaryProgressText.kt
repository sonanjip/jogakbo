package io.github.taehunkim.jogakbo.jobs

import android.content.Context
import io.github.taehunkim.jogakbo.R
import io.github.taehunkim.jogakbo.summary.SummaryProgress

fun summaryProgressText(context: Context, progress: SummaryProgress): String = with(progress) {
    when {
        final -> context.getString(R.string.summary_progress_final)
        depth == 0 -> context.getString(R.string.summary_progress_parts, done, total, total - done)
        else -> context.getString(R.string.summary_progress_merge, depth, done, total, total - done)
    }
}
