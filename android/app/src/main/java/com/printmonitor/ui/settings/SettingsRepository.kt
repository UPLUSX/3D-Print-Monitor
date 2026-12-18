package com.printmonitor.ui.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 应用设置项 key。**冻结约定**：NotifierImpl（monitor 模块）与本仓库读取同一个
 * SharedPreferences 文件 `printmonitor_settings`，key 与取值必须保持一致：
 *
 *  - [SOUND_ENABLED]  Boolean，默认 true
 *  - [SOUND_REPEAT]   String，取值 "once" / "three" / "loop"，默认 "three"
 *  - [RUN_AT_STARTUP] Boolean，默认 false
 *  - [THEME_MODE]     String，取值 "system" / "light" / "dark"，默认 "system"
 *  - [DYNAMIC_COLOR]  Boolean，默认 true
 */
object AppSettingsKeys {
    const val PREFS_NAME = "printmonitor_settings"

    const val THEME_MODE = "theme_mode"
    const val DYNAMIC_COLOR = "dynamic_color"
    const val SOUND_ENABLED = "sound_enabled"
    const val SOUND_REPEAT = "sound_repeat"
    const val RUN_AT_STARTUP = "run_at_startup"
    /** 首次「后台常驻」引导是否已被用户关闭（仅本机引导状态，不影响功能）。 */
    const val BG_GUIDE_DISMISSED = "bg_guide_dismissed"

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    const val REPEAT_ONCE = "once"
    const val REPEAT_THREE = "three"
    const val REPEAT_LOOP = "loop"
}

/** 界面主题：跟随系统 / 固定浅色 / 固定深色。 */
enum class ThemeMode(val storageValue: String) {
    System(AppSettingsKeys.THEME_SYSTEM),
    Light(AppSettingsKeys.THEME_LIGHT),
    Dark(AppSettingsKeys.THEME_DARK),
    ;

    companion object {
        fun fromStorage(value: String?): ThemeMode =
            entries.firstOrNull { it.storageValue == value } ?: System
    }
}

/** 提示音循环次数：1 次 / 3 次 / 无限循环（直到用户确认提醒）。 */
enum class SoundRepeatMode(val storageValue: String) {
    Once(AppSettingsKeys.REPEAT_ONCE),
    ThreeTimes(AppSettingsKeys.REPEAT_THREE),
    Loop(AppSettingsKeys.REPEAT_LOOP),
    ;

    companion object {
        fun fromStorage(value: String?): SoundRepeatMode =
            entries.firstOrNull { it.storageValue == value } ?: ThreeTimes
    }
}

/** 用户设置的快照。默认值与 Windows 版 AppSettings 保持一致。 */
data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.System,
    val dynamicColor: Boolean = true,
    val soundEnabled: Boolean = true,
    val soundRepeat: SoundRepeatMode = SoundRepeatMode.ThreeTimes,
    val runAtStartup: Boolean = false,
)

/**
 * 设置读写接口。界面只依赖它，具体实现（SharedPreferences）由 AppContainer 创建。
 * 所有写操作立即更新 [settings] 并异步落盘。
 */
interface SettingsRepository {
    val settings: StateFlow<AppSettings>

    fun setThemeMode(mode: ThemeMode)

    fun setDynamicColor(enabled: Boolean)

    fun setSoundEnabled(enabled: Boolean)

    fun setSoundRepeat(mode: SoundRepeatMode)

    fun setRunAtStartup(enabled: Boolean)
}

/**
 * SharedPreferences 实现。
 *
 * 注意：提示音开关 / 循环次数由 monitor 模块的 NotifierImpl 读取**同一个** prefs 文件，
 * 因此这里不做任何缓存隔离，写入直接落在 [AppSettingsKeys.PREFS_NAME] 上。
 */
class SharedPreferencesSettingsRepository(context: Context) : SettingsRepository {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(AppSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(read())

    override val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    override fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(AppSettingsKeys.THEME_MODE, mode.storageValue).apply()
        _settings.value = _settings.value.copy(themeMode = mode)
    }

    override fun setDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean(AppSettingsKeys.DYNAMIC_COLOR, enabled).apply()
        _settings.value = _settings.value.copy(dynamicColor = enabled)
    }

    override fun setSoundEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(AppSettingsKeys.SOUND_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(soundEnabled = enabled)
    }

    override fun setSoundRepeat(mode: SoundRepeatMode) {
        prefs.edit().putString(AppSettingsKeys.SOUND_REPEAT, mode.storageValue).apply()
        _settings.value = _settings.value.copy(soundRepeat = mode)
    }

    override fun setRunAtStartup(enabled: Boolean) {
        prefs.edit().putBoolean(AppSettingsKeys.RUN_AT_STARTUP, enabled).apply()
        _settings.value = _settings.value.copy(runAtStartup = enabled)
    }

    private fun read(): AppSettings = AppSettings(
        themeMode = ThemeMode.fromStorage(prefs.getString(AppSettingsKeys.THEME_MODE, null)),
        dynamicColor = prefs.getBoolean(AppSettingsKeys.DYNAMIC_COLOR, true),
        soundEnabled = prefs.getBoolean(AppSettingsKeys.SOUND_ENABLED, true),
        soundRepeat = SoundRepeatMode.fromStorage(prefs.getString(AppSettingsKeys.SOUND_REPEAT, null)),
        runAtStartup = prefs.getBoolean(AppSettingsKeys.RUN_AT_STARTUP, false),
    )
}

/**
 * 给非 Composable 组件（开机接收器、NotifierImpl）读取设置用的小工具。
 * 与 [SharedPreferencesSettingsRepository] 使用同一个 prefs 文件。
 */
object SettingsPrefs {
    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(AppSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)

    fun isRunAtStartupEnabled(context: Context): Boolean =
        prefs(context).getBoolean(AppSettingsKeys.RUN_AT_STARTUP, false)

    fun isSoundEnabled(context: Context): Boolean =
        prefs(context).getBoolean(AppSettingsKeys.SOUND_ENABLED, true)

    fun soundRepeat(context: Context): SoundRepeatMode =
        SoundRepeatMode.fromStorage(prefs(context).getString(AppSettingsKeys.SOUND_REPEAT, null))
}
