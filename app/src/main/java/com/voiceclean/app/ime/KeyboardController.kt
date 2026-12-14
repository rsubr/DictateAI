package com.voiceclean.app.ime

import com.voiceclean.app.audio.AudioSource
import com.voiceclean.app.audio.MicPermissionException
import com.voiceclean.app.data.HistoryRepository
import com.voiceclean.app.dictation.DictationSession
import com.voiceclean.app.dictation.SessionArbiter
import com.voiceclean.app.di.EngineProvider
import com.voiceclean.app.di.EngineStatus
import com.voiceclean.app.llm.CleanupService
import com.voiceclean.app.llm.Style
import com.voiceclean.app.stt.Transcriber
import com.voiceclean.app.ui.DictationInsert
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Phase { Idle, Recording, Finishing, Review, Cleaning }

data class PanelState(
    val phase: Phase = Phase.Idle,
    val loadingModel: Boolean = false,
    val level: Float = 0f,
    /** Live transcript while recording, the text to insert in review. */
    val text: String = "",
    /** Length of the provisional tail of [text]. */
    val partialLen: Int = 0,
    /** Review text before "Clean"; non-null = it can be restored. */
    val original: String? = null,
    val password: Boolean = false,
    val needsMic: Boolean = false,
    val sttAvailable: Boolean = true,
    val llmAvailable: Boolean = false,
    val engineMsg: String? = null,
    val message: String? = null,
    /** "Back" was tapped: insert and leave as soon as the text is ready. */
    val inserting: Boolean = false,
    /** Text of an earlier dictation that was never inserted and can be restored. */
    val previous: String? = null,
)

/** A dictation that was never inserted. */
data class Held(val text: String, val private: Boolean)

/** In memory only; outlives the keyboard service, which Android destroys when the keyboard is switched. */
class DictationHold {
    var held: Held? = null
}

/**
 * State machine of the voice keyboard panel: recording starts when the keyboard appears, "Back" inserts and leaves.
 * Free of Android UI so it is unit tested; [VoiceImeService] renders [state] and is the [Host].
 * Call everything on [scope]'s (main) thread. [scope] must outlive the service so that a hidden take can finish.
 */
class KeyboardController(
    private val engines: EngineProvider,
    private val createTranscriber: () -> Transcriber,
    /** A fresh source per take: a stopping take and the next one can overlap. */
    private val audioSource: () -> AudioSource,
    private val cleanup: CleanupService,
    private val history: HistoryRepository,
    private val autoCleanup: suspend () -> Boolean,
    private val hasMicPermission: () -> Boolean,
    private val scope: CoroutineScope,
    private val host: Host,
    private val hold: DictationHold = DictationHold(),
    private val arbiter: SessionArbiter? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    interface Host {
        /** Commits [text] to the current text field; false if there is nowhere to put it. */
        fun commit(text: String): Boolean
        /** Returns to the previous keyboard (or offers the picker). */
        fun switchAway()
    }

    /** One recording. */
    private class Take(val field: String, val orientation: Int, val startedAt: Long, var private: Boolean) {
        lateinit var session: DictationSession
        var job: Job? = null
        /** Text recorded before this take (rotation, restore); shown and inserted in front of it. */
        var prefix = ""
        var historyId = 0L
        /** The take this one continues, while that one may still be transcribing. */
        var predecessor: Take? = null
        var successor: Take? = null

        /** A take made by [restore] never recorded. */
        fun cancelSession() { if (::session.isInitialized) session.cancel() }
    }

    private val _state = MutableStateFlow(PanelState())
    val state: StateFlow<PanelState> = _state.asStateFlow()

    private var take: Take? = null
    private var cleanupJob: Job? = null
    private var field = ""
    private var privateField = false
    private var visible = false
    private var orientation = 0
    private var hiddenAt = 0L

    private val observers = listOf(
        scope.launch {
            combine(engines.sttAvailable, engines.llmAvailable) { a, b -> a to b }
                .collect { (s, l) -> _state.update { it.copy(sttAvailable = s, llmAvailable = l) } }
        },
        scope.launch {
            combine(engines.sttState, engines.llmState) { a, b -> a to b }.collect { (a, b) ->
                val msg = when {
                    a.status == EngineStatus.Loading -> "Loading speech model..."
                    b.status == EngineStatus.Loading -> "Loading language model..."
                    a.status == EngineStatus.Error -> a.message
                    b.status == EngineStatus.Error -> b.message
                    else -> null
                }
                _state.update { it.copy(engineMsg = msg) }
            }
        },
    )

    /**
     * The keyboard is bound to a text field. [newEditor] is false when the app only restarted input on the same one.
     * [field] identifies the field as far as Android lets us.
     */
    fun onInput(field: String, password: Boolean, private: Boolean, newEditor: Boolean) {
        if (newEditor) onHidden() // whatever was running belongs to the old field
        this.field = field
        privateField = private
        if (password && visible) { // the same editor turned into a password field
            onHidden()
            visible = true
            reset(password = true)
        }
        _state.update { it.copy(password = password, needsMic = it.needsMic && !hasMicPermission()) }
    }

    /** The keyboard appeared: start recording. Repeated calls while visible do nothing. */
    fun onShown(orientation: Int = 0) {
        if (visible) return
        visible = true
        this.orientation = orientation
        val password = _state.value.password
        val old = take
        if (old != null && !password && continues(old, orientation)) {
            start(old)
        } else {
            reset(password)
            start()
        }
    }

    /** A rotation, or an app re-creating its field right after the keyboard came up: carry on with the same text. */
    private fun continues(old: Take, orientation: Int): Boolean {
        val now = clockMs()
        if (old.field != field || old.private != privateField) return false
        return (old.orientation != orientation && now - hiddenAt < ROTATION_MS) ||
            (now - old.startedAt < RESTART_MS && now - hiddenAt < RESTART_MS)
    }

    /** The keyboard was hidden or the field is going away: stop the mic, keep the text, never insert it by itself. */
    fun onHidden() {
        if (!visible) return
        visible = false
        hiddenAt = clockMs()
        _state.update { it.copy(inserting = false) }
        when (_state.value.phase) {
            Phase.Recording -> stop()
            Phase.Cleaning -> {
                cleanupJob?.cancel()
                _state.update { it.copy(phase = Phase.Review, text = it.original ?: it.text, original = null) }
                keep()
            }
            Phase.Review -> keep()
            else -> Unit // a finishing take keeps its text when it is done
        }
    }

    /** The service is being destroyed. A take that is still transcribing finishes and is kept. */
    fun destroy() {
        onHidden()
        observers.forEach { it.cancel() }
    }

    private fun keep() {
        val st = _state.value
        if (st.text.isNotBlank()) hold.held = Held(st.text, take?.private ?: privateField)
    }

    private fun reset(password: Boolean) {
        cleanupJob?.cancel()
        take = null
        _state.update { it.copy(phase = Phase.Idle, loadingModel = false, level = 0f, text = "", partialLen = 0,
            original = null, message = null, inserting = false, previous = if (password) null else hold.held?.text) }
    }

    /** The mic button: stop when recording, otherwise record (again). */
    fun mic() {
        when (_state.value.phase) {
            Phase.Recording -> stop()
            Phase.Finishing -> Unit
            else -> start()
        }
    }

    private fun start(predecessor: Take? = null) {
        val st = _state.value
        if (st.password) return
        if (!hasMicPermission()) {
            _state.update { it.copy(needsMic = true, message = "Allow the microphone in DictateAI first.") }
            return
        }
        if (!st.sttAvailable) {
            _state.update { it.copy(message = "Download a speech model in DictateAI first.") }
            return
        }
        cleanupJob?.cancel()
        val t = Take(field, orientation, clockMs(), privateField)
        if (predecessor != null) {
            t.predecessor = predecessor
            predecessor.successor = t
            if (predecessor.job?.isCompleted != false) {
                t.prefix = st.text
                t.historyId = predecessor.historyId
            }
            hold.held = null
        }
        take = t
        _state.update { it.copy(phase = Phase.Recording, loadingModel = true, text = t.prefix, partialLen = 0, original = null,
            level = 0f, needsMic = false, message = null, inserting = false, previous = hold.held?.text) }
        t.session = DictationSession(engines, createTranscriber, audioSource(), scope, listener(t), arbiter)
        t.session.start()
    }

    private fun listener(t: Take) = object : DictationSession.Listener {
        private val live get() = take === t && _state.value.phase == Phase.Recording

        override fun onTranscript(full: String, partial: String) {
            if (!live) return
            val text = join(t.prefix, full)
            _state.update { it.copy(text = text, partialLen = partial.trim().length.coerceAtMost(text.length)) }
        }
        override fun onLevel(level: Float) {
            if (live) _state.update { it.copy(level = level) }
        }
        override fun onReady() {
            if (take === t) _state.update { it.copy(loadingModel = false) }
        }
        override fun onLoadFailed(e: Throwable) {
            if (take !== t) return
            _state.update { it.copy(phase = if (t.prefix.isBlank()) Phase.Idle else Phase.Review, loadingModel = false,
                text = t.prefix, partialLen = 0, inserting = false, message = e.message ?: "Could not load the speech model") }
        }
        override fun onError(e: Throwable) {
            if (take !== t) return
            _state.update { it.copy(needsMic = e is MicPermissionException,
                message = if (e is MicPermissionException) "Allow the microphone in DictateAI first." else "Audio/transcription error: ${e.message}") }
            if (live) stop()
        }
        override fun onAutoStop() {
            if (live) stop()
        }
    }

    fun stop() {
        val t = take ?: return
        if (_state.value.phase != Phase.Recording) return
        val durationMs = clockMs() - t.startedAt
        _state.update { it.copy(phase = Phase.Finishing, loadingModel = false, level = 0f) }
        t.job = scope.launch { finish(t, durationMs) }
    }

    private suspend fun finish(t: Take, durationMs: Long) {
        val said = t.session.stop()?.trim() // null: load failure, already reported
        t.predecessor?.job?.join()
        t.predecessor = null
        if (said == null && t.prefix.isBlank()) return
        val text = join(t.prefix, said.orEmpty())
        if (text.isNotEmpty() && !t.private) save(t, text, durationMs)
        t.successor?.let { next -> // continued in a new take, which shows and inserts the whole text
            next.prefix = text
            next.historyId = t.historyId
            return
        }
        if (take !== t || !visible) {
            if (text.isNotEmpty()) hold.held = Held(text, t.private)
            if (take !== t) {
                if (!_state.value.password) _state.update { it.copy(previous = hold.held?.text) }
                return
            }
        }
        if (said == null) return
        if (text.isEmpty()) {
            val leave = _state.value.inserting
            _state.update { it.copy(phase = Phase.Idle, text = "", partialLen = 0, inserting = false,
                message = it.message ?: "No speech detected.") }
            if (leave) host.switchAway()
            return
        }
        _state.update { it.copy(phase = Phase.Review, text = text, partialLen = 0) }
        val auto = visible && autoCleanup()
        if (take !== t || _state.value.phase != Phase.Review) return // inserted, cancelled or replaced meanwhile
        if (auto && visible && _state.value.llmAvailable) clean()
        else if (_state.value.inserting) deliver(leave = true)
    }

    private suspend fun save(t: Take, text: String, durationMs: Long) {
        val row = if (t.historyId == 0L) null else history.get(t.historyId)
        if (row == null) t.historyId = history.add(text, text, Style.Original.label, durationMs)
        else history.update(row.copy(rawText = text, cleanedText = text, style = Style.Original.label))
    }

    /** The "Back" key: finish whatever is going on, insert it, and return to the previous keyboard. */
    fun back() {
        val st = _state.value
        if (st.inserting) return
        if (st.password) return host.switchAway()
        when (st.phase) {
            Phase.Recording -> {
                _state.update { it.copy(inserting = true) }
                stop()
            }
            Phase.Finishing, Phase.Cleaning -> _state.update { it.copy(inserting = true) }
            Phase.Review -> deliver(leave = true)
            Phase.Idle -> host.switchAway()
        }
    }

    /** The "Insert" button: insert the reviewed text and stay. */
    fun insert() {
        if (_state.value.phase == Phase.Review) deliver(leave = false)
    }

    private fun deliver(leave: Boolean) {
        val st = _state.value
        if (!visible || st.password) return
        if (st.text.isNotBlank() && !host.commit(st.text)) {
            _state.update { it.copy(inserting = false, message = "Could not insert here. Use Copy and paste.") }
            return
        }
        take = null
        hold.held = null
        _state.update { it.copy(phase = Phase.Idle, text = "", original = null, inserting = false, previous = null,
            message = "Inserted.") }
        if (leave) host.switchAway()
    }

    /** Puts an earlier, never inserted dictation in front of the current one. */
    fun restore() {
        val held = hold.held ?: return
        val st = _state.value
        if (st.password || st.phase == Phase.Finishing || st.phase == Phase.Cleaning) return
        hold.held = null
        val t = take ?: Take(field, orientation, clockMs(), privateField).also { take = it }
        t.private = t.private || held.private
        if (st.phase == Phase.Recording) {
            t.prefix = join(held.text, t.prefix)
            _state.update { it.copy(text = join(held.text, it.text), previous = null) }
        } else {
            _state.update { it.copy(phase = Phase.Review, text = join(held.text, it.text), original = null,
                previous = null, message = null) }
        }
    }

    /** Runs the language model cleanup on the review text. */
    fun clean() {
        val st = _state.value
        if (st.phase != Phase.Review || !st.llmAvailable || st.text.isBlank()) return
        val base = st.original ?: st.text
        _state.update { it.copy(phase = Phase.Cleaning, original = base, message = null) }
        cleanupJob = scope.launch {
            try {
                engines.ensureLlmLoaded()
                val r = cleanup.run(base, Style.Clean) { partial -> _state.update { it.copy(text = partial) } }
                _state.update { it.copy(phase = Phase.Review, text = r.text, original = base.takeIf { b -> b != r.text },
                    message = if (r.fellBack) "Cleanup looked unreliable; kept your words." else null) }
                updateHistory(r.text, if (r.text != base) Style.Clean else Style.Original)
                if (_state.value.inserting) deliver(leave = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(phase = Phase.Review, text = base, original = null, message = e.message ?: "Cleanup failed") }
                if (_state.value.inserting) deliver(leave = true)
            } finally {
                engines.releaseLlmWhenIdle()
            }
        }
    }

    /** Back to the dictated words after "Clean". */
    fun revert() {
        val o = _state.value.original ?: return
        cleanupJob?.cancel()
        _state.update { it.copy(phase = Phase.Review, text = o, original = null, message = null, inserting = false) }
        scope.launch { updateHistory(o, Style.Original) }
    }

    /** Discards the recording / review. */
    fun cancel() {
        cleanupJob?.cancel()
        var t = take
        while (t != null) {
            val running = t.job?.isCompleted != true
            t.job?.cancel()
            if (running) t.cancelSession()
            t = t.predecessor
        }
        take = null
        _state.update { it.copy(phase = Phase.Idle, loadingModel = false, level = 0f, text = "", partialLen = 0,
            original = null, message = null, inserting = false) }
    }

    fun onCopied() = _state.update { it.copy(message = "Copied.") }

    private suspend fun updateHistory(text: String, style: Style) {
        val id = take?.historyId ?: 0L
        if (id == 0L) return
        val e = history.get(id) ?: return
        history.update(e.copy(cleanedText = text, style = style.label))
    }

    private fun join(a: String, b: String) = when {
        a.isEmpty() -> b
        b.isEmpty() -> a
        else -> DictationInsert.apply(a, a.length, a.length, 0, b).text
    }

    private companion object {
        const val ROTATION_MS = 5_000L
        const val RESTART_MS = 1_500L
    }
}
