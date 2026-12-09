package com.example

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.example.data.PreferencesRepository
import com.example.data.StorageRepository
import com.example.model.ThemeMode
import com.example.transfer.FileTransferManager
import kotlinx.coroutines.runBlocking

class TextPadApp : Application() {

    lateinit var preferencesRepository: PreferencesRepository
        private set

    lateinit var storageRepository: StorageRepository
        private set

    lateinit var fileTransferManager: FileTransferManager
        private set

    override fun onCreate() {
        super.onCreate()
        preferencesRepository = PreferencesRepository(this)
        storageRepository = StorageRepository(this)
        fileTransferManager = FileTransferManager(this, storageRepository)

        val savedTheme = runBlocking { preferencesRepository.getThemeModeSync() }
        applyThemeMode(savedTheme)
    }

    companion object {
        fun applyThemeMode(mode: ThemeMode) {
            val nightMode = when (mode) {
                ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            }
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }
}
