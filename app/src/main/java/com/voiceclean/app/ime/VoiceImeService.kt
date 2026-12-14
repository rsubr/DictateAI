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
            audioSource = { audio.also { audio = AudioRecorder(applicationContext) } },
            cleanup = CleanupService(engine = { container.llmEngine }, modelName = { container.engineProvider.llmModelName() }),
            history = container.historyRepository,
            autoCleanup = { container.settingsRepository.settings.first().autoCleanup },
            hasMicPermission = { checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            scope = container.keyboardScope, // a hidden take must finish even if the service is destroyed
            host = host,
            hold = container.dictationHold,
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
        input(info, restarting)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        input(info, restarting = true) // a new editor was already reported by onStartInput
        container.engineProvider.warmUpStt()
        controller.onShown(resources.configuration.orientation)
        val next = audio
        scope.launch(Dispatchers.IO) { runCatching { next.prepare() } }
    }

    private fun input(info: EditorInfo?, restarting: Boolean) = controller.onInput(
        field = "${info?.packageName}/${info?.fieldId}/${info?.inputType}",
        password = EditorRules.isPassword(info?.inputType ?: 0),
        private = EditorRules.isPrivate(info?.imeOptions ?: 0),
        newEditor = !restarting,
    )

    override fun onFinishInputView(finishingInput: Boolean) {
        controller.onHidden()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        controller.onHidden()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        controller.destroy()
        scope.cancel()
        audio.release()
        panel = null
        super.onDestroy()
    }

    private val host = object : KeyboardController.Host {
        override fun commit(text: String): Boolean {
            val ic = currentInputConnection ?: return false
            return ic.commitText(EditorRules.commitString(ic.getTextBeforeCursor(1, 0), ic.getTextAfterCursor(1, 0), text), 1)
        }

        override fun switchAway() {
            if (!switchToPreviousInputMethod()) actions.pickKeyboard()
        }
    }

    private val actions = object : KeyboardPanel.Actions {
        override fun mic() = controller.mic()
        override fun clean() = controller.clean()
        override fun revert() = controller.revert()
        override fun cancel() = controller.cancel()

        override fun insert() = controller.insert()
        override fun restore() = controller.restore()

        override fun copy() {
            val text = controller.state.value.text
            if (text.isBlank()) return
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Dictation", text))
            controller.onCopied()
        }

        override fun backspace() = sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)

        /** A literal line break, not the Enter key: apps that send on Enter do not send. */
        override fun newline() { currentInputConnection?.commitText("\n", 1) }

        override fun back() = controller.back()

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
