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
)

/**
 * State machine of the voice keyboard panel: record -> review -> insert. Free of Android UI so it is unit tested;
 * [VoiceImeService] renders [state] and owns the InputConnection. Call everything on [scope]'s (main) thread.
 */
class KeyboardController(
    private val engines: EngineProvider,
    private val createTranscriber: () -> Transcriber,
    private val audioSource: AudioSource,
    private val cleanup: CleanupService,
    private val history: HistoryRepository,
    private val autoCleanup: suspend () -> Boolean,
    private val hasMicPermission: () -> Boolean,
    private val scope: CoroutineScope,
    private val arbiter: SessionArbiter? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(PanelState())
    val state: StateFlow<PanelState> = _state.asStateFlow()

    private var session: DictationSession? = null
    private var finishJob: Job? = null
    private var cleanupJob: Job? = null
    private var privateField = false
    private var startedAt = 0L
    private var historyId = 0L

    init {
        scope.launch {
            combine(engines.sttAvailable, engines.llmAvailable) { a, b -> a to b }
                .collect { (s, l) -> _state.update { it.copy(sttAvailable = s, llmAvailable = l) } }
        }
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
        }
    }

    /** The keyboard is attached to a (new) text field. */
    fun onField(password: Boolean, private: Boolean) {
        privateField = private
        if (password && _state.value.phase == Phase.Recording) cancel()
        _state.update { it.copy(password = password, needsMic = it.needsMic && !hasMicPermission()) }
    }

    /** The keyboard was hidden: stop the mic, keep what was said for review. */
    fun onHidden() {
        if (_state.value.phase == Phase.Recording) stop()
    }

    /** The mic button: stop when recording, otherwise record (again). */
    fun mic() {
        when (_state.value.phase) {
            Phase.Recording -> stop()
            Phase.Finishing -> Unit
            else -> start()
        }
    }

    private fun start() {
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
        historyId = 0
        startedAt = clockMs()
        _state.update { it.copy(phase = Phase.Recording, loadingModel = true, text = "", partialLen = 0, original = null,
            level = 0f, needsMic = false, message = null) }
        val s = DictationSession(engines, createTranscriber, audioSource, scope, listener, arbiter)
        session = s
        s.start()
    }

    private val listener = object : DictationSession.Listener {
        override fun onTranscript(full: String, partial: String) {
            if (_state.value.phase == Phase.Recording) {
                _state.update { it.copy(text = full, partialLen = partial.trim().length.coerceAtMost(full.length)) }
            }
        }
        override fun onLevel(level: Float) {
            if (_state.value.phase == Phase.Recording) _state.update { it.copy(level = level) }
        }
        override fun onReady() = _state.update { it.copy(loadingModel = false) }
        override fun onLoadFailed(e: Throwable) {
            session = null
            _state.update { it.copy(phase = Phase.Idle, loadingModel = false, message = e.message ?: "Could not load the speech model") }
        }
        override fun onError(e: Throwable) {
            _state.update { it.copy(needsMic = e is MicPermissionException,
                message = if (e is MicPermissionException) "Allow the microphone in DictateAI first." else "Audio/transcription error: ${e.message}") }
            if (_state.value.phase == Phase.Recording) stop()
        }
        override fun onAutoStop() {
            if (_state.value.phase == Phase.Recording) stop()
        }
    }

    fun stop() {
        val s = session ?: return
        if (_state.value.phase != Phase.Recording) return
        val durationMs = clockMs() - startedAt
        _state.update { it.copy(phase = Phase.Finishing, loadingModel = false, level = 0f) }
        finishJob = scope.launch {
            val text = s.stop()?.trim() ?: return@launch // load failure was already reported
            session = null
            if (text.isEmpty()) {
                _state.update { it.copy(phase = Phase.Idle, text = "", partialLen = 0, message = it.message ?: "No speech detected.") }
                return@launch
            }
            _state.update { it.copy(phase = Phase.Review, text = text, partialLen = 0) }
            if (!privateField) historyId = history.add(text, text, Style.Original.label, durationMs)
            if (autoCleanup() && _state.value.llmAvailable && _state.value.phase == Phase.Review) clean()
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(phase = Phase.Review, text = base, original = null, message = e.message ?: "Cleanup failed") }
            } finally {
                engines.releaseLlmWhenIdle()
            }
        }
    }

    /** Back to the dictated words after "Clean". */
    fun revert() {
        val o = _state.value.original ?: return
        cleanupJob?.cancel()
        _state.update { it.copy(phase = Phase.Review, text = o, original = null, message = null) }
        scope.launch { updateHistory(o, Style.Original) }
    }

    /** Discards the recording / review. */
    fun cancel() {
        finishJob?.cancel()
        cleanupJob?.cancel()
        session?.cancel()
        session = null
        _state.update { it.copy(phase = Phase.Idle, loadingModel = false, level = 0f, text = "", partialLen = 0, original = null, message = null) }
    }

    /** The text to insert, or null when there is nothing to insert here (not in review, or a password field). */
    fun textToInsert(): String? = _state.value.let { if (it.phase == Phase.Review && !it.password) it.text else null }

    /** Result of the InputConnection commit. */
    fun onInserted(ok: Boolean) {
        _state.update {
            if (ok) it.copy(phase = Phase.Idle, text = "", original = null, message = "Inserted.")
            else it.copy(message = "Could not insert here. Use Copy and paste.")
        }
    }

    fun onCopied() = _state.update { it.copy(message = "Copied.") }

    private suspend fun updateHistory(text: String, style: Style) {
        if (historyId == 0L) return
        val e = history.get(historyId) ?: return
        history.update(e.copy(cleanedText = text, style = style.label))
    }
}
