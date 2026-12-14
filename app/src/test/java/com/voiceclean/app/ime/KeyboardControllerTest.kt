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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardControllerTest {
    private class Mic : AudioSource {
        var starts = 0
        var stops = 0
        private val stopped = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        override fun chunks(): Flow<FloatArray> = flow { starts++; emit(FloatArray(1600)); stopped.receive() }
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

    private class Engines(var sessions: Int = 0, val failLoad: Boolean = false, val load: CompletableDeferred<Unit>? = null) :
        EngineProvider by NoopEngineProvider {
        override suspend fun ensureSttLoaded() { load?.await(); if (failLoad) throw IllegalStateException("boom") }
        override fun beginSession() { sessions++ }
        override fun endSession() { sessions-- }
        override fun releaseLlmWhenIdle() {}
    }

    private val mics = mutableListOf<Mic>()
    private val starts get() = mics.sumOf { it.starts }
    private val stops get() = mics.sumOf { it.stops }
    private val dao = Dao()
    private val hold = DictationHold()
    private var permission = true
    private var now = 100_000L

    private class Field : KeyboardController.Host {
        val committed = mutableListOf<String>()
        var switches = 0
        var accepts = true
        override fun commit(text: String): Boolean = accepts.also { if (it) committed += text }
        override fun switchAway() { switches++ }
    }

    private val host = Field()

    private fun TestScope.controller(engines: Engines = Engines(), result: String = "hello world", auto: Boolean = false) =
        KeyboardController(
            engines, { Scribe(result) }, { Mic().also { mics += it } },
            CleanupService(engine = { FakeLlmEngine() }, modelName = { "fake" }),
            HistoryRepository(dao), { auto }, { permission }, backgroundScope, host, hold, SessionArbiter(), { now },
        ).also { runCurrent() }

    private fun KeyboardController.open(field: String = "a", password: Boolean = false, private: Boolean = false, orientation: Int = 1) {
        onInput(field, password, private, newEditor = true)
        onShown(orientation)
    }

    private fun TestScope.settle() { advanceTimeBy(10_000); runCurrent() } // advanceUntilIdle skips background delays

    @Test fun showingTheKeyboardStartsRecordingOnce() = runTest {
        val c = controller()
        c.open(); runCurrent()
        c.onInput("a", password = false, private = false, newEditor = false); c.onShown(1); runCurrent()
        assertEquals(Phase.Recording, c.state.value.phase)
        assertEquals("hel", c.state.value.text)
        assertEquals(1, starts)
        assertEquals(0, stops)
    }

    @Test fun backWhileRecordingInsertsOnceAndSwitches() = runTest {
        val engines = Engines()
        val c = controller(engines)
        c.open(); runCurrent()
        c.back(); c.back()
        assertTrue(c.state.value.inserting)
        assertEquals(Phase.Finishing, c.state.value.phase)
        c.back(); settle()
        assertEquals(listOf("hello world"), host.committed)
        assertEquals(1, host.switches)
        assertEquals("hello world", dao.rows.values.single().rawText)
        assertEquals(0, engines.sessions)
        assertNull(hold.held)
    }

    @Test fun backBeforeTheModelLoadedKeepsTheAudio() = runTest {
        val load = CompletableDeferred<Unit>()
        val c = controller(Engines(load = load))
        c.open(); runCurrent()
        assertEquals(1, starts) // captured while loading
        assertTrue(c.state.value.loadingModel)
        c.back(); runCurrent()
        assertTrue(host.committed.isEmpty())
        load.complete(Unit); settle()
        assertEquals(listOf("hello world"), host.committed)
    }

    @Test fun backAfterStopInsertsTheReviewedText() = runTest {
        val c = controller()
        c.open(); runCurrent(); c.mic(); settle()
        assertEquals(Phase.Review, c.state.value.phase)
        c.back()
        assertEquals(listOf("hello world"), host.committed)
        assertEquals(1, host.switches)
    }

    @Test fun insertThenBackDoesNotInsertTwice() = runTest {
        val c = controller()
        c.open(); runCurrent(); c.mic(); settle()
        c.insert(); c.back()
        assertEquals(listOf("hello world"), host.committed)
        assertEquals(1, host.switches)
    }

    @Test fun backWithAutoCleanupInsertsTheCleanedText() = runTest {
        val c = controller(auto = true)
        c.open(); runCurrent(); c.back(); settle()
        assertEquals(1, host.committed.size)
        assertEquals(dao.rows.values.single().cleanedText, host.committed.single())
        assertEquals(1, host.switches)
    }

    @Test fun backWithNoSpeechJustSwitches() = runTest {
        val c = controller(result = " ")
        c.open(); runCurrent(); c.back(); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals(1, host.switches)
    }

    @Test fun cancelThenBackInsertsNothing() = runTest {
        val engines = Engines()
        val c = controller(engines)
        c.open(); runCurrent(); c.cancel(); c.back(); settle()
        c.onShown(1); runCurrent()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertTrue(host.committed.isEmpty())
        assertEquals(1, host.switches)
        assertEquals(0, engines.sessions)
    }

    @Test fun cancelWhileFinishingInsertsNothing() = runTest {
        val c = controller()
        c.open(); runCurrent(); c.back(); c.cancel(); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals(0, host.switches)
    }

    @Test fun refusedCommitStaysAndKeepsTheText() = runTest {
        host.accepts = false
        val c = controller()
        c.open(); runCurrent(); c.back(); settle()
        assertEquals(Phase.Review, c.state.value.phase)
        assertEquals("hello world", c.state.value.text)
        assertEquals(0, host.switches)
    }

    @Test fun fieldChangeNeverInsertsIntoTheNewFieldAndOffersTheText() = runTest {
        val c = controller()
        c.open("a"); runCurrent()
        c.back(); now += 3_000
        c.open("b"); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals(0, host.switches)
        assertEquals(Phase.Recording, c.state.value.phase)
        assertEquals("hello world", c.state.value.previous)
        assertEquals(2, starts)
        c.restore(); c.back(); settle()
        assertEquals(listOf("hello world hello world"), host.committed)
    }

    @Test fun hiddenTextIsOfferedByTheNextKeyboardInstance() = runTest {
        val engines = Engines()
        val first = controller(engines)
        first.open(); runCurrent()
        first.destroy(); settle()
        assertEquals(1, stops)
        assertEquals(0, engines.sessions)
        val second = controller()
        second.open(); runCurrent()
        assertEquals(Phase.Recording, second.state.value.phase)
        assertEquals("hello world", second.state.value.previous)
        second.cancel(); second.back()
        assertTrue(host.committed.isEmpty())
    }

    @Test fun rotationContinuesTheSameDictation() = runTest {
        val c = controller()
        c.open(orientation = 1); runCurrent()
        now += 4_000
        c.onHidden()
        c.open(orientation = 2); runCurrent()
        assertEquals(Phase.Recording, c.state.value.phase)
        c.back(); settle()
        assertEquals(listOf("hello world hello world"), host.committed)
        assertEquals("hello world hello world", dao.rows.values.single().rawText)
    }

    @Test fun passwordFieldNeverRecordsAndBackSwitches() = runTest {
        val c = controller()
        c.open(password = true); c.mic(); runCurrent()
        c.back()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals(0, starts)
        assertEquals(1, host.switches)
    }

    @Test fun turningIntoAPasswordFieldStopsAndHidesTheText() = runTest {
        val engines = Engines()
        val c = controller(engines)
        c.open(); runCurrent()
        c.onInput("a", password = true, private = false, newEditor = false); settle()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals("", c.state.value.text)
        assertNull(c.state.value.previous)
        assertEquals(0, engines.sessions)
        c.back()
        assertTrue(host.committed.isEmpty())
    }

    @Test fun hidingStopsTheMicAndKeepsTheText() = runTest {
        val c = controller()
        c.open(); runCurrent()
        c.onHidden(); settle()
        assertEquals(1, stops)
        assertEquals("hello world", hold.held?.text)
        assertTrue(host.committed.isEmpty())
    }

    @Test fun missingPermissionAsksForTheApp() = runTest {
        permission = false
        val c = controller()
        c.open()
        assertTrue(c.state.value.needsMic)
        assertEquals(Phase.Idle, c.state.value.phase)
        c.back()
        assertEquals(1, host.switches)
    }

    @Test fun loadFailureEndsTheSession() = runTest {
        val engines = Engines(failLoad = true)
        val c = controller(engines)
        c.open(); settle()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals("boom", c.state.value.message)
        assertEquals(0, engines.sessions)
    }

    @Test fun privateFieldIsNotSavedToHistory() = runTest {
        val c = controller()
        c.open(private = true); runCurrent(); c.mic(); settle()
        assertEquals(Phase.Review, c.state.value.phase)
        assertTrue(dao.rows.isEmpty())
    }

    @Test fun silenceReturnsToIdle() = runTest {
        val c = controller(result = " ")
        c.open(); runCurrent(); c.mic(); settle()
        assertEquals(Phase.Idle, c.state.value.phase)
        assertEquals("No speech detected.", c.state.value.message)
    }

    @Test fun cleanCanBeRevertedToTheDictatedWords() = runTest {
        val c = controller()
        c.open(); runCurrent(); c.mic(); settle()
        c.clean()
        assertEquals("hello world", c.state.value.original)
        c.revert(); settle()
        assertEquals(Phase.Review, c.state.value.phase)
        assertNull(c.state.value.original)
        c.back()
        assertEquals(listOf("hello world"), host.committed)
    }
}
