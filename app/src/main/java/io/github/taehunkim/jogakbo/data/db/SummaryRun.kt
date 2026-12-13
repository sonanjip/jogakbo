package io.github.taehunkim.jogakbo.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import io.github.taehunkim.jogakbo.summary.SummaryProgress

enum class SummaryPause {
    NONE, RETRY, BUSY, QUOTA, FOREGROUND, MODEL, CHANGED, STOPPED, ERROR
}

@Entity(
    tableName = "summary_runs",
    foreignKeys = [ForeignKey(entity = NoteEntity::class, parentColumns = ["id"], childColumns = ["noteId"], onDelete = ForeignKey.CASCADE)],
)
data class SummaryRun(
    @PrimaryKey val noteId: Long,
    val generation: String,
    val signature: String? = null,
    val depth: Int = 0,
    val final: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val pause: SummaryPause = SummaryPause.NONE,
    val retryAt: Long = 0,
    val retries: Int = 0,
    val quotaRetried: Boolean = false,
    val autoResume: Boolean = false,
    val nano: Boolean = false,
) {
    val progress get() = SummaryProgress(depth, final, done, total)

    fun withProgress(value: SummaryProgress) =
        copy(depth = value.depth, final = value.final, done = value.done, total = value.total)
}

@Entity(
    tableName = "summary_steps",
    primaryKeys = ["noteId", "stepKey"],
    foreignKeys = [ForeignKey(entity = SummaryRun::class, parentColumns = ["noteId"], childColumns = ["noteId"], onDelete = ForeignKey.CASCADE)],
)
data class SummaryStepEntity(val noteId: Long, val stepKey: String, val answer: String?)
