package com.voiceclean.app.ime

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import com.voiceclean.app.MainActivity
import com.voiceclean.app.VoiceCleanApp
import com.voiceclean.app.audio.AudioRecorder
import com.voiceclean.app.llm.CleanupService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Voice-only keyboard. No microphone foreground service: the system binds the visible keyboard with foreground,
 * while-in-use capabilities, and recording stops as soon as it is hidden. Never sends or performs editor actions.
 */
class VoiceImeService : InputMethodService() {
    private val container get() = (application as VoiceCleanApp).container
    private lateinit var scope: CoroutineScope
    private lateinit var audio: AudioRecorder
    private lateinit var controller: KeyboardController
    private var panel: KeyboardPanel? = null

    override fun onCreate() {
        super.onCreate()
        scope = MainScope()
        audio = AudioRecorder(applicationContext)
        controller = KeyboardController(
            engines = container.engineProvider,
            createTranscriber = container::createTranscriber,
            audioSource = audio,
            cleanup = CleanupService(engine = { container.llmEngine }, modelName = { container.engineProvider.llmModelName() }),
            history = container.historyRepository,
            autoCleanup = { container.settingsRepository.settings.first().autoCleanup },
            hasMicPermission = { checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            scope = scope,
            arbiter = container.sessionArbiter,
        )
        scope.launch { controller.state.collect { panel?.render(it) } }
    }

    override fun onCreateInputView(): View {
        val p = KeyboardPanel(this, actions)
        panel = p
        p.render(controller.state.value)
        return p.root
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        field(info)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        field(info)
        container.engineProvider.warmUpStt()
        scope.launch(Dispatchers.IO) { runCatching { audio.prepare() } }
    }

    private fun field(info: EditorInfo?) =
        controller.onField(EditorRules.isPassword(info?.inputType ?: 0), EditorRules.isPrivate(info?.imeOptions ?: 0))

    override fun onFinishInputView(finishingInput: Boolean) {
        controller.onHidden()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        controller.onHidden()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        controller.cancel()
        scope.cancel()
        audio.release()
        panel = null
        super.onDestroy()
    }

    private val actions = object : KeyboardPanel.Actions {
        override fun mic() = controller.mic()
        override fun clean() = controller.clean()
        override fun revert() = controller.revert()
        override fun cancel() = controller.cancel()

        override fun insert() {
            val text = controller.textToInsert() ?: return
            val ic = currentInputConnection
            val ok = ic != null &&
                ic.commitText(EditorRules.commitString(ic.getTextBeforeCursor(1, 0), ic.getTextAfterCursor(1, 0), text), 1)
            controller.onInserted(ok)
        }

        override fun copy() {
            val text = controller.state.value.text
            if (text.isBlank()) return
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Dictation", text))
            controller.onCopied()
        }

        override fun backspace() = sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)

        /** A literal line break, not the Enter key: apps that send on Enter do not send. */
        override fun newline() { currentInputConnection?.commitText("\n", 1) }

        override fun previousKeyboard() {
            if (!switchToPreviousInputMethod()) pickKeyboard()
        }

        override fun pickKeyboard() = getSystemService(InputMethodManager::class.java).showInputMethodPicker()

        override fun openApp() {
            val tab = if (controller.state.value.needsMic) MainActivity.TAB_SETTINGS else MainActivity.TAB_MODELS
            startActivity(
                Intent(this@VoiceImeService, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_TAB, tab)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }
}
