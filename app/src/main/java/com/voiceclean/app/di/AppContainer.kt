package com.voiceclean.app.di

import android.content.Context
import androidx.room.Room
import com.voiceclean.app.data.AppDatabase
import com.voiceclean.app.data.HistoryRepository
import com.voiceclean.app.data.SettingsRepository
import com.voiceclean.app.llm.FakeLlmEngine
import com.voiceclean.app.llm.LlmEngine
import com.voiceclean.app.stt.FakeSttEngine
import com.voiceclean.app.stt.SttEngine
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient

/** Manual DI. Phase B/C swap the fake engines for real ones here. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val db by lazy { Room.databaseBuilder(appContext, AppDatabase::class.java, "voiceclean.db").addMigrations(com.voiceclean.app.data.MIGRATION_1_2).build() }

    /** One dictation at a time across the Home screen and the voice keyboard. */
    val sessionArbiter = com.voiceclean.app.dictation.SessionArbiter()

    /** Voice keyboard state that must survive its service (destroyed on every keyboard switch). */
    val keyboardScope = kotlinx.coroutines.MainScope()
    val dictationHold = com.voiceclean.app.ime.DictationHold()
    val historyRepository by lazy { HistoryRepository(db.transcriptionDao()) }
    val settingsRepository by lazy { SettingsRepository(appContext) }
    val httpClient by lazy { OkHttpClient() }
    // Engines: real native engine wrapped so we fall back to the fake until a model has loaded OK.
    // Callers must `load(path, ...)` the active model; load failures leave the fake in place (check lastError).
    // Backend is chosen per model (catalog `backend`): Whisper = batch engine, Parakeet = native streaming engine (ONNX Runtime).
    val sttEngine: SttEngine by lazy {
        com.voiceclean.app.stt.FallbackSttEngine(
            com.voiceclean.app.stt.RoutingSttEngine(com.voiceclean.app.stt.WhisperEngine(appContext), com.voiceclean.app.stt.ParakeetEngine()),
            FakeSttEngine(),
        ).also {
            it.ensureLoaded = { engineProvider.ensureSttLoaded() }
        }
    }
    private val routingStt get() = (sttEngine as? com.voiceclean.app.stt.FallbackSttEngine)?.routing

    /** Creates the transcriber matching the loaded speech model's backend (call after `ensureSttLoaded`). */
    fun createTranscriber(): com.voiceclean.app.stt.Transcriber = when (val b = routingStt?.activeBackend ?: com.voiceclean.app.stt.SttBackend.WHISPER) {
        com.voiceclean.app.stt.SttBackend.WHISPER ->
            com.voiceclean.app.stt.StreamingTranscriber(sttEngine, com.voiceclean.app.audio.EnergyVad())
        com.voiceclean.app.stt.SttBackend.PARAKEET_ONNX ->
            com.voiceclean.app.stt.NativeStreamingTranscriber(checkNotNull(routingStt) { "no routing STT engine" }.parakeet, com.voiceclean.app.audio.EnergyVad())
    }
    /** Backend is chosen per model file: `.pte` -> ExecuTorch-QNN, GGUF -> llama.cpp. */
    val llmEngine: LlmEngine by lazy {
        com.voiceclean.app.llm.FallbackLlmEngine(
            com.voiceclean.app.llm.RoutingLlmEngine(
                com.voiceclean.app.llm.LlamaCppEngine(appContext),
                com.voiceclean.app.llm.ExecuTorchQnnEngine(appContext, httpClient),
            ), FakeLlmEngine(),
        )
    }
    private val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    /** Loads the real engines lazily on the active models (see [RealEngineProvider]). */
    val engineProvider: EngineProvider by lazy {
        RealEngineProvider(appContext, modelRepository, settingsRepository, sttEngine, llmEngine, appScope)
    }
    val diagnostics by lazy { com.voiceclean.app.diag.Diagnostics(appContext, this, appScope) }

    // --- Models (M3) ---
    val downloadManager by lazy {
        com.voiceclean.app.models.DownloadManager(
            httpClient.newBuilder().readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build(),
            tokenProvider = { settingsRepository.hfToken.first().ifBlank { null } },
        )
    }
    val modelRepository by lazy {
        com.voiceclean.app.models.ModelRepository(appContext, settingsRepository, downloadManager, httpClient)
    }
}
