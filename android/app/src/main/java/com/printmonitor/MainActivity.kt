package com.printmonitor

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.printmonitor.monitor.MonitorService
import com.printmonitor.ui.MonitorAppRoot
import com.printmonitor.ui.settings.ThemeMode
import com.printmonitor.ui.theme.PrintMonitorTheme
import com.printmonitor.ui.viewmodel.AddDeviceViewModel
import com.printmonitor.ui.viewmodel.MonitorViewModel
import com.printmonitor.ui.viewmodel.PcSyncViewModel
import com.printmonitor.ui.viewmodel.SettingsViewModel

/**
 * 唯一 Activity：edge-to-edge + Compose。
 *
 * 职责：
 *  - 拉起前台监控服务（若已在运行则幂等）；
 *  - 注入 AppContainer 里的接口实现，创建应用级 MonitorViewModel / SettingsViewModel；
 *  - 按「浅色 / 深色 / 跟随系统」设置 + 动态取色开关应用 Material 3 主题，并同步系统栏图标明暗。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as PrintMonitorApp).container
        // 监控服务内部从同一个 AppContainer 取 monitor 实例；重复调用 startForegroundService 是幂等的。
        startMonitorService()

        setContent {
            val monitorViewModel: MonitorViewModel = viewModel(
                factory = remember {
                    MonitorViewModel.factory(
                        repository = container.monitorRepository,
                        history = container.taskHistoryStore,
                        transitions = container.transitionLog,
                        notifier = container.notifier,
                        settingsRepository = container.settingsRepository,
                        context = container.appContext,
                    )
                },
            )
            val settingsViewModel: SettingsViewModel = viewModel(
                factory = remember { SettingsViewModel.factory(container.settingsRepository) },
            )
            val pcSyncViewModel: PcSyncViewModel = viewModel(
                factory = remember {
                    PcSyncViewModel.factory(
                        manager = container.pcSyncManager,
                        localSettings = container.syncLocalSettings,
                        context = container.appContext,
                    )
                },
            )
            val addDeviceViewModelFactory = remember {
                AddDeviceViewModel.factory(
                    context = container.appContext,
                    discovery = container.discoveryService,
                    registry = container.deviceRegistry,
                    monitor = container.monitor,
                    // PC 在线且已配对时，拓竹设备不再强制手填访问码（由 PC 快照下发，§9）。
                    pcModeProvider = { container.pcSyncManager.isPcMode() },
                )
            }

            val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
            val darkTheme = when (settings.themeMode) {
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
                ThemeMode.System -> isSystemInDarkTheme()
            }

            // edge-to-edge 下让状态栏 / 导航栏图标明暗跟随应用主题（而不是系统主题）。
            val view = LocalView.current
            if (!view.isInEditMode) {
                SideEffect {
                    val window = (view.context as? Activity)?.window ?: return@SideEffect
                    val controller = WindowCompat.getInsetsController(window, view)
                    controller.isAppearanceLightStatusBars = !darkTheme
                    controller.isAppearanceLightNavigationBars = !darkTheme
                }
            }

            PrintMonitorTheme(
                darkTheme = darkTheme,
                dynamicColor = settings.dynamicColor,
            ) {
                MonitorAppRoot(
                    monitorViewModel = monitorViewModel,
                    settingsViewModel = settingsViewModel,
                    syncViewModel = pcSyncViewModel,
                    addDeviceViewModelFactory = addDeviceViewModelFactory,
                    appVersion = container.appVersion,
                )
            }
        }
    }

    private fun startMonitorService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, MonitorService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "启动监控服务失败", t)
        }
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
