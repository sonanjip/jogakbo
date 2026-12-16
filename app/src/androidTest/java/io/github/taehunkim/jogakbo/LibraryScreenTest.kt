package io.github.taehunkim.jogakbo

import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.taehunkim.jogakbo.data.db.JobState
import io.github.taehunkim.jogakbo.data.db.NoteEntity
import io.github.taehunkim.jogakbo.data.db.NoteKind
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class LibraryScreenTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun opensRecentNoteWithSummaryAndOriginal() {
        val c = (rule.activity.application as JogakboApp).container
        val dao = c.db.noteDao()
        val capture = InstrumentationRegistry.getArguments().getString("capture") == "true"
        fun hold() { if (capture) SystemClock.sleep(2_800) }
        val title = "Seaside field trip"
        val now = System.currentTimeMillis()
        val ids = runBlocking {
            c.settings.setOnboardingDone(true)
            listOf(
                NoteEntity(uuid = UUID.randomUUID().toString(), kind = NoteKind.MEMO, title = title,
                    body = "Meet at the north pier at 9 AM. Pack a field notebook, water and a windbreaker.\n\nAt low tide, follow the marked coastal path to the observation point.",
                    summary = "Meet at the north pier at 9 AM. Bring a field notebook and water.",
                    summaryState = JobState.DONE, createdAt = now, updatedAt = now),
                NoteEntity(uuid = UUID.randomUUID().toString(), kind = NoteKind.MEMO, title = "Trip supplies",
                    body = "Paper maps and pencils", createdAt = now - 60_000, updatedAt = now - 60_000),
            ).map { dao.insert(it) }
        }
        try {
            val note = rule.onNodeWithText(title)
            rule.waitUntil(10_000) { runCatching { note.assertIsDisplayed() }.isSuccess }
            hold()
            note.performClick()
            rule.onNodeWithTag("summary_text").assertIsDisplayed()
            hold()
            rule.onNodeWithTag("note_body").performScrollTo().assertIsDisplayed()
            hold()
        } finally {
            runBlocking { ids.forEach { dao.delete(it) } }
        }
    }
}
