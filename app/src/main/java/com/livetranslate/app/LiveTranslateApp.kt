package com.livetranslate.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.livetranslate.app.audio.LocalAsr
import com.livetranslate.app.data.ApiKeyStore
import com.livetranslate.app.data.UserSettingsRepository
import com.livetranslate.app.util.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class LiveTranslateApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var settingsRepository: UserSettingsRepository
        private set
    lateinit var apiKeyStore: ApiKeyStore
        private set

    override fun onCreate() {
        super.onCreate()
        AppStrings.init(this)
        settingsRepository = UserSettingsRepository(this)
        apiKeyStore = ApiKeyStore(this)
        // Keep the on-device recognizer in sync with the "local transcription" settings.
        LocalAsr.init(this)
        appScope.launch {
            settingsRepository.settings
                .map { it.localAsrEnabled to it.localAsrLanguage }
                .distinctUntilChanged()
                .collect { (enabled, language) -> LocalAsr.configure(enabled, language) }
        }
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_SUBTITLE,
            getString(R.string.notification_channel_subtitle),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_SUBTITLE = "subtitle_session"
    }
}
