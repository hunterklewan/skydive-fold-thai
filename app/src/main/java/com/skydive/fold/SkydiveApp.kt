package com.skydive.fold

import android.app.Application
import android.content.ComponentCallbacks2
import com.skydive.fold.core.config.AgentConfigStore
import com.skydive.fold.core.fold.FoldDisplayManager
import com.skydive.fold.core.live.GeminiLiveEngine
import com.skydive.fold.core.llm.SkydiveHttpClient
import com.skydive.fold.core.memory.MemoryDatabase
import com.skydive.fold.core.memory.ThreeTierMemoryManager
import com.skydive.fold.core.perception.MediaProjectionVisionEngine
import com.skydive.fold.core.routing.AgentOrchestrator
import com.skydive.fold.core.shizuku.ShizukuBridge
import com.skydive.fold.core.voice.GeminiVoicePreview
import com.skydive.fold.core.voice.VoiceController

class SkydiveApp : Application() {

    lateinit var configStore: AgentConfigStore
        private set
    lateinit var shizukuBridge: ShizukuBridge
        private set
    lateinit var mediaProjectionEngine: MediaProjectionVisionEngine
        private set
    lateinit var memoryDatabase: MemoryDatabase
        private set
    lateinit var memoryManager: ThreeTierMemoryManager
        private set
    lateinit var foldDisplayManager: FoldDisplayManager
        private set
    lateinit var orchestrator: AgentOrchestrator
        private set
    lateinit var voiceController: VoiceController
        private set
    lateinit var liveEngine: GeminiLiveEngine
        private set
    val voicePreview: GeminiVoicePreview by lazy { GeminiVoicePreview(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        configStore = AgentConfigStore(this)
        shizukuBridge = ShizukuBridge(this, configStore).apply { init() }
        mediaProjectionEngine = MediaProjectionVisionEngine(this)
        memoryDatabase = MemoryDatabase(this)
        memoryManager = ThreeTierMemoryManager(memoryDatabase)
        foldDisplayManager = FoldDisplayManager()
        orchestrator = AgentOrchestrator(configStore, memoryManager)
        voiceController = VoiceController(this)
        liveEngine = GeminiLiveEngine(this, configStore, memoryManager)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            SkydiveHttpClient.evictIdleConnections()
        }
    }

    companion object {
        lateinit var instance: SkydiveApp
            private set
    }
}
