package io.github.taehunkim.jogakbo

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.taehunkim.jogakbo.data.db.AppDatabase
import io.github.taehunkim.jogakbo.data.db.JobState
import io.github.taehunkim.jogakbo.data.db.NoteEntity
import io.github.taehunkim.jogakbo.data.db.NoteKind
import io.github.taehunkim.jogakbo.jobs.SummaryJob
import io.github.taehunkim.jogakbo.data.db.SummaryPause
import io.github.taehunkim.ondolsaem.sdk.HostCallException
import io.github.taehunkim.ondolsaem.sdk.OndolSaem
import io.github.taehunkim.jogakbo.ml.TextModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A summary that waits for its pass must survive a language model that is out of reach at that moment: it goes back to
 * waiting (the next idle, scheduled or manual pass tries again) instead of failing for good; the manual pass also
 * retries summaries that failed earlier.
 */
@RunWith(AndroidJUnit4::class)
class SummaryRetryTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val c get() = (ctx.applicationContext as JogakboApp).container
    private lateinit var db: AppDatabase
    private var model: TextModel? = null
    private val body = "We fly to Jeju on Friday and return on Sunday. Book the hotel near the beach, rent a car, and check the weather."

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
        c.models.textOverride = { model }
    }

    @After fun tearDown() { c.models.textOverride = null; db.close() }

    private fun job() = SummaryJob(ctx, db.noteDao(), c.models, c.settings, FakeJobs())

    private suspend fun note(state: JobState): Long = db.noteDao().insert(
        NoteEntity(uuid = java.util.UUID.randomUUID().toString(), kind = NoteKind.MEMO, title = "Trip", body = body, summaryState = state, createdAt = 1, updatedAt = 1),
    )

    @Test fun missingModelKeepsAWaitingSummaryWaiting() = runBlocking {
        val id = note(JobState.DEFERRED)
        model = null
        assertFalse(job().run(id, keepWaiting = true))
        assertEquals(JobState.DEFERRED, db.noteDao().get(id)!!.summaryState)
        assertTrue(db.noteDao().deferredSummaries().contains(id))
    }

    @Test fun withoutKeepWaitingItStillFailsAsBefore() = runBlocking {
        val id = note(JobState.QUEUED)
        model = null
        assertTrue(job().run(id))
        assertEquals(JobState.FAILED, db.noteDao().get(id)!!.summaryState)
    }

    @Test fun theNextPassSummarizesIt() = runBlocking {
        val id = note(JobState.DEFERRED)
        model = null
        job().run(id, keepWaiting = true)
        model = FakeText()
        assertTrue(job().run(id, keepWaiting = true))
        val n = db.noteDao().get(id)!!
        assertEquals(JobState.DONE, n.summaryState)
        assertEquals("- the summary", n.summary)
    }

    @Test fun resumesAtTheFirstUnfinishedDocumentPart() = runBlocking {
        val dao = db.noteDao()
        val text = (1..80).joinToString("\n\n") { "## Page $it\n\n" + body.repeat(3) }
        val id = dao.insert(NoteEntity(uuid = "document", kind = NoteKind.DOCUMENT, title = "Report",
            body = text, summaryState = JobState.QUEUED, createdAt = 1, updatedAt = 1))
        val inputs = mutableListOf<String>()
        var fail = true
        var now = 1_000L
        model = object : TextModel {
            override val modelId = "local"
            override val contextTokens = 2048
            override suspend fun generate(system: String, user: String, onToken: (String) -> Unit): String {
                inputs += user
                if (fail && inputs.size == 3) throw HostCallException(OndolSaem.Errors.MODEL_FAILED, "disconnected")
                return "- Saved an important point."
            }
        }
        fun summaryJob() = SummaryJob(ctx, dao, c.models, c.settings, FakeJobs(), clock = { now })
        summaryJob().run(id)
        val paused = dao.summaryRun(id)!!
        assertEquals(SummaryPause.RETRY, paused.pause)
        assertEquals(2, paused.done)
        assertTrue(paused.autoResume)
        assertEquals(3, inputs.size)
        summaryJob().run(id)
        assertEquals(3, inputs.size)
        now = paused.retryAt
        fail = false
        summaryJob().run(id, wakeGeneration = paused.generation, wakeAt = paused.retryAt)
        assertEquals(inputs[2], inputs[3])
        assertEquals(1, inputs.count { it == inputs[0] })
        assertEquals(1, inputs.count { it == inputs[1] })
        assertEquals(JobState.DONE, dao.get(id)!!.summaryState)
        assertEquals(null, dao.summaryRun(id))
        assertEquals(null, dao.summaryStep(id, "0:0"))
    }

    @Test fun nanoQuotaHonorsDelayAndSecondFailureRequiresManualResume() = runBlocking {
        val dao = db.noteDao()
        val id = note(JobState.QUEUED)
        var now = 1_000L
        var visible = false
        var calls = 0
        model = object : TextModel {
            override val modelId = SummaryJob.NANO_ID
            override val contextTokens = 4096
            override suspend fun generate(system: String, user: String, onToken: (String) -> Unit): String {
                calls++
                if (calls <= 2) throw HostCallException(OndolSaem.Errors.MODEL_QUOTA, "0:Daily quota")
                return "- Done."
            }
        }
        fun summaryJob() = SummaryJob(ctx, dao, c.models, c.settings, FakeJobs(), clock = { now }, visible = { visible })
        summaryJob().run(id)
        assertEquals(SummaryPause.FOREGROUND, dao.summaryRun(id)!!.pause)
        assertEquals(0, calls)
        visible = true
        summaryJob().run(id)
        val first = dao.summaryRun(id)!!
        assertEquals(SummaryPause.QUOTA, first.pause)
        assertTrue(first.autoResume)
        assertEquals(now + 3_600_000L, first.retryAt)
        assertFalse(dao.requeueSummary(id, now))
        now = first.retryAt
        summaryJob().run(id, wakeGeneration = first.generation, wakeAt = first.retryAt)
        val second = dao.summaryRun(id)!!
        assertFalse(second.autoResume)
        now = second.retryAt
        summaryJob().run(id)
        assertEquals(2, calls)
        assertTrue(dao.requeueSummary(id, now))
        summaryJob().run(id)
        assertEquals(3, calls)
        assertEquals(JobState.DONE, dao.get(id)!!.summaryState)
    }

    @Test fun failedSummariesAreListedForTheManualPass() = runBlocking {
        val failed = note(JobState.FAILED)
        val waiting = note(JobState.DEFERRED)
        assertEquals(listOf(failed), db.noteDao().failedSummaries())
        assertEquals(listOf(waiting), db.noteDao().deferredSummaries())
    }
}
