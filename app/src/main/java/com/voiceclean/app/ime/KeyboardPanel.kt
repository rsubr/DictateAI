package com.voiceclean.app.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** The keyboard's views (plain Views: an input method window has no activity lifecycle for Compose). */
class KeyboardPanel(context: Context, private val actions: Actions) {
    interface Actions {
        fun mic()
        fun clean()
        fun revert()
        fun cancel()
        fun insert()
        fun copy()
        fun backspace()
        fun newline()
        fun back()
        fun restore()
        fun pickKeyboard()
        fun openApp()
    }

    private val ctx = ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault_DayNight)
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun button(label: String, description: String = label, onClick: () -> Unit) = Button(ctx).apply {
        text = label
        contentDescription = description
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: Pair<View, Float>) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { (v, w) -> addView(v, LinearLayout.LayoutParams(if (w > 0f) 0 else WRAP_CONTENT, WRAP_CONTENT, w)) }
    }

    private val status = TextView(ctx).apply { gravity = Gravity.CENTER; maxLines = 2; textSize = 13f }
    private val transcript = TextView(ctx).apply { textSize = 17f; setPadding(dp(8), dp(4), dp(8), dp(4)) }
    private val scroll = ScrollView(ctx).apply { addView(transcript) }
    private val open = button("Open DictateAI") { actions.openApp() }
    private val insert = button("Insert") { actions.insert() }.apply { setTypeface(typeface, Typeface.BOLD) }
    private val clean = button("Clean") { if (showingCleaned) actions.revert() else actions.clean() }
    private val copy = button("Copy") { actions.copy() }
    private val again = button("Re-record") { actions.mic() }
    private val review = row(insert to 1f, clean to 1f, copy to 1f, again to 1.3f)
    private val cancel = button("Cancel") { actions.cancel() }
    private val mic = button("Speak") { actions.mic() }.apply { textSize = 18f; minHeight = dp(64) }
    private var showingCleaned = false
    private val restore = button("Restore previous text") { actions.restore() }
    private val back = button("⌨ Back", "Insert and return to the previous keyboard") { actions.back() }

    val root: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(6), dp(4), dp(6), dp(4))
        val pick = button("Keyboards", "Choose keyboard") { actions.pickKeyboard() }
        addView(row(back to 0f, status to 1f, pick to 0f))
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, dp(96)))
        addView(open)
        addView(restore)
        addView(review)
        addView(row(cancel to 1f, mic to 2f, repeating(button("⌫", "Backspace") { actions.backspace() }) to 0.7f,
            button("⏎", "New line") { actions.newline() } to 0.7f))
        // keep clear of the navigation bar when the window is drawn edge to edge
        setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(dp(6), dp(4), dp(6), dp(4) + insets.getInsets(WindowInsets.Type.navigationBars()).bottom)
            insets
        }
    }

    /** Hold to repeat. */
    @SuppressLint("ClickableViewAccessibility")
    private fun repeating(b: Button): Button {
        val repeat = object : Runnable {
            override fun run() {
                actions.backspace()
                b.postDelayed(this, 60)
            }
        }
        b.setOnLongClickListener { repeat.run(); true }
        b.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) b.removeCallbacks(repeat)
            false
        }
        return b
    }

    fun render(s: PanelState) {
        status.text = when {
            s.password -> "Voice typing is off in password fields."
            s.inserting -> if (s.phase == Phase.Cleaning) "Cleaning, then inserting..." else "Transcribing, then inserting..."
            s.message != null -> s.message
            s.phase == Phase.Recording && s.loadingModel -> "Loading model (you can talk already)..."
            s.phase == Phase.Recording -> "Listening " + "●".repeat(1 + (s.level * 4).toInt().coerceIn(0, 4))
            s.phase == Phase.Finishing -> "Transcribing..."
            s.phase == Phase.Cleaning -> s.engineMsg ?: "Cleaning..."
            s.phase == Phase.Review -> "Back inserts and returns"
            !s.sttAvailable -> "No speech model downloaded."
            else -> s.engineMsg ?: "DictateAI voice keyboard"
        }
        val text = SpannableString(s.text)
        if (s.partialLen > 0) {
            text.setSpan(ForegroundColorSpan(transcript.currentTextColor and 0x00ffffff or 0x80000000.toInt()),
                (s.text.length - s.partialLen).coerceAtLeast(0), s.text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        transcript.text = text
        if (s.phase == Phase.Recording || s.phase == Phase.Cleaning) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

        val reviewing = s.phase == Phase.Review || s.phase == Phase.Cleaning
        review.visibility = if (reviewing) View.VISIBLE else View.GONE
        showingCleaned = reviewing && s.original != null // while cleaning: tap to stop and keep your words
        insert.isEnabled = s.phase == Phase.Review && !s.password
        clean.text = if (showingCleaned) "Original" else "Clean"
        clean.isEnabled = showingCleaned || (s.phase == Phase.Review && s.llmAvailable)
        copy.isEnabled = s.phase == Phase.Review
        again.isEnabled = s.phase == Phase.Review && !s.password
        open.visibility = if (s.needsMic || !s.sttAvailable) View.VISIBLE else View.GONE
        back.isEnabled = !s.inserting
        restore.visibility = if (s.previous != null && (s.phase == Phase.Idle || s.phase == Phase.Recording ||
                s.phase == Phase.Review)) View.VISIBLE else View.GONE
        cancel.isEnabled = s.phase != Phase.Idle
        mic.text = when (s.phase) { Phase.Recording -> "■ Stop"; Phase.Finishing -> "..."; else -> "🎙 Speak" }
        mic.isEnabled = !s.password && s.phase != Phase.Finishing
    }
}
