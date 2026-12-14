@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.voiceclean.app.ime

import com.voiceclean.app.audio.AudioSource
import com.voiceclean.app.data.HistoryRepository
import com.voiceclean.app.data.TranscriptionDao
import com.voiceclean.app.data.TranscriptionEntity
import com.voiceclean.app.dictation.SessionArbiter
import com.voiceclean.app.di.EngineProvider
import com.voiceclean.app.di.NoopEngineProvider
import com.voiceclean.app.llm.CleanupService
import com.voiceclean.app.llm.FakeLlmEngine
import com.voiceclean.app.stt.Transcriber
import com.voiceclean.app.stt.Transcript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardControllerTest {
    private class Mic : AudioSource {
        var stops = 0
        private val stopped = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        override fun chunks(): Flow<FloatArray> = flow { emit(FloatArray(1600)); stopped.receive() }
        override fun stopCapture() { stops++; stopped.trySend(Unit) }
    }

    private class Scribe(private val result: String) : Transcriber {
        override val transcript = MutableStateFlow(Transcript())
        override val level = MutableStateFlow(0f)
        override val autoStopped = MutableStateFlow(false)
        override val error = MutableStateFlow<Throwable?>(null)
        override val modelLoading = MutableStateFlow(false)
        private var job: Job? = null
        override fun start(scope: CoroutineScope, audio: Flow<FloatArray>): Job =
            scope.launch { audio.collect { transcript.value = Transcript(partial = "hel") } }.also { job = it }
        override suspend fun stop(): String { job?.join(); return result }
        override fun insertBreak() {}
    }

    private class Dao : TranscriptionDao {
        val rows = LinkedHashMap<Long, TranscriptionEntity>()
        override fun observeAll() = flowOf(rows.values.toList())
        override fun search(q: String) = observeAll()
        override suspend fun get(id: Long) = rows[id]
        override suspend fun deleteById(id: Long) { rows.remove(id) }
        override suspend fun insert(e: TranscriptionEntity): Long = (rows.size + 1L).also { rows[it] = e.copy(id = it) }
        override suspend fun update(e: TranscriptionEntity) { rows[e.id] = e }
        override suspend fun delete(e: TranscriptionEntity) { rows.remove(e.id) }
        override suspend fun clear() = rows.clear()
    }

    private class Engines(var sessions: Int = 0, val failLoad: Boolean = false) : EngineProvider by NoopEngineProvider {
        override suspend fun ensureSttLoaded() { if (failLoad) throw IllegalStateException("boom") }
        override fun beginSession() { sessions++ }
        override fun endSession() { sessions-- }
        override fun releaseLlmWhenIdle() {}
    }

    private val mic = Mic()
    private val dao = Dao()
    private var permission = true

    private fun TestScope.controller(engines: Engines = Engines(), result: String = "hello world", auto: Boolean = false) =
        KeyboardController(
            engines, { Scribe(result) }, mic,
            CleanupService(engine = { FakeLlmEngine() }, modelName = { "fake" }),
            HistoryRepository(dao), { auto }, { permission }, backgroundScope, SessionArbiter(),
        ).also { runCurrent() }

    @Test fun recordReviewInsert() = runTest {
        val engines = Engines()
        val c = controller(engines)
        c.mic(); runCurrent()
        assertEquals(Phase.Recording, c.state.value.phase)
        assertEquals("hel", c.state.value.text)
        assertNull(c.textToInsert())
        c.mic(); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Review, c.state.value.phase)
        assertEquals("hello world", c.textToInsert())
        assertEquals("hello world", dao.rows.values.single().rawText)
        assertEquals(0, engines.sessions)
        c.onInserted(true)
        assertEquals(Phase.Idle, c.state.value.phase)
    }

    @Test fun passwordFieldNeverRecords() = runTest {
        val c = controller()
        c.onField(password = true, private = false)
        c.mic(); runCurrent()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals(0, mic.stops)
    }

    @Test fun movingToPasswordFieldAbortsRecording() = runTest {
        val engines = Engines()
        val c = controller(engines)
        c.mic(); runCurrent()
        c.onField(password = true, private = false); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals("", c.state.value.text)
        assertEquals(0, engines.sessions)
        assertTrue(dao.rows.isEmpty())
    }

    @Test fun hidingStopsTheMicAndKeepsTheText() = runTest {
        val c = controller()
        c.mic(); runCurrent()
        c.onHidden(); advanceUntilIdle(); runCurrent()
        assertEquals(1, mic.stops)
        assertEquals(Phase.Review, c.state.value.phase)
    }

    @Test fun missingPermissionAsksForTheApp() = runTest {
        permission = false
        val c = controller()
        c.mic()
        assertTrue(c.state.value.needsMic)
        assertEquals(Phase.Idle, c.state.value.phase)
    }

    @Test fun loadFailureEndsTheSession() = runTest {
        val engines = Engines(failLoad = true)
        val c = controller(engines)
        c.mic(); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals("boom", c.state.value.message)
        assertEquals(0, engines.sessions)
    }

    @Test fun privateFieldIsNotSavedToHistory() = runTest {
        val c = controller()
        c.onField(password = false, private = true)
        c.mic(); runCurrent(); c.mic(); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Review, c.state.value.phase)
        assertTrue(dao.rows.isEmpty())
    }

    @Test fun silenceReturnsToIdle() = runTest {
        val c = controller(result = " ")
        c.mic(); runCurrent(); c.mic(); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals("No speech detected.", c.state.value.message)
    }

    @Test fun cancelDiscards() = runTest {
        val engines = Engines()
        val c = controller(engines)
        c.mic(); runCurrent(); c.cancel(); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals(0, engines.sessions)
    }

    @Test fun cleanCanBeRevertedToTheDictatedWords() = runTest {
        val c = controller()
        c.mic(); runCurrent(); c.mic(); advanceUntilIdle(); runCurrent()
        c.clean()
        assertEquals("hello world", c.state.value.original)
        c.revert(); advanceUntilIdle(); runCurrent()
        assertEquals(Phase.Review, c.state.value.phase)
        assertEquals("hello world", c.textToInsert())
        assertNull(c.state.value.original)
    }
}
