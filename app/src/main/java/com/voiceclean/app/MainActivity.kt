package com.voiceclean.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.voiceclean.app.ui.VoiceCleanNav
import com.voiceclean.app.ui.theme.VoiceCleanTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    /** Tab asked for by the voice keyboard; consumed by the navigation. */
    private val tabRequest = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as VoiceCleanApp).container
        if (savedInstanceState == null) tabRequest.value = intent.getStringExtra(EXTRA_TAB)
        setContent { VoiceCleanTheme { VoiceCleanNav(container, tabRequest) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        tabRequest.value = intent.getStringExtra(EXTRA_TAB)
    }

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_SETTINGS = "settings"
        const val TAB_MODELS = "models"
    }
}
