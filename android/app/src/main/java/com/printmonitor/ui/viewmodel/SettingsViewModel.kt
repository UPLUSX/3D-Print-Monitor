package com.printmonitor.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.printmonitor.ui.settings.AppSettings
import com.printmonitor.ui.settings.SettingsRepository
import com.printmonitor.ui.settings.SoundRepeatMode
import com.printmonitor.ui.settings.ThemeMode
import kotlinx.coroutines.flow.StateFlow

/**
 * 设置页 ViewModel：把 SharedPreferences 仓库包装成 StateFlow 并转发写操作。
 * 主题改变会立即反映到整个应用（MainActivity 收集同一份设置）。
 */
class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = settingsRepository.settings

    fun setThemeMode(mode: ThemeMode) = settingsRepository.setThemeMode(mode)

    fun setDynamicColor(enabled: Boolean) = settingsRepository.setDynamicColor(enabled)

    fun setSoundEnabled(enabled: Boolean) = settingsRepository.setSoundEnabled(enabled)

    fun setSoundRepeat(mode: SoundRepeatMode) = settingsRepository.setSoundRepeat(mode)

    fun setRunAtStartup(enabled: Boolean) = settingsRepository.setRunAtStartup(enabled)

    companion object {
        fun factory(settingsRepository: SettingsRepository): ViewModelProvider.Factory = viewModelFactory {
            initializer { SettingsViewModel(settingsRepository) }
        }
    }
}
