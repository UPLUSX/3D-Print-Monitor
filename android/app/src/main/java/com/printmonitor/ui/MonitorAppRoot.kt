@file:OptIn(ExperimentalMaterial3Api::class)

package com.printmonitor.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.printmonitor.R
import com.printmonitor.monitor.MonitorService
import com.printmonitor.ui.background.BackgroundGuideDialog
import com.printmonitor.ui.background.BackgroundKeeper
import com.printmonitor.ui.components.DeleteDeviceDialog
import com.printmonitor.ui.components.RenameDeviceDialog
import com.printmonitor.ui.components.TestAlertDialog
import com.printmonitor.ui.components.notificationsGranted
import com.printmonitor.ui.screens.AddDeviceScreen
import com.printmonitor.ui.screens.AlertsScreen
import com.printmonitor.ui.screens.DeviceDetailScreen
import com.printmonitor.ui.screens.HomeScreen
import com.printmonitor.ui.screens.SettingsScreen
import com.printmonitor.ui.viewmodel.AddDeviceViewModel
import com.printmonitor.ui.viewmodel.DetailSegment
import com.printmonitor.ui.viewmodel.DeviceUiModel
import com.printmonitor.ui.viewmodel.MonitorViewModel
import com.printmonitor.ui.viewmodel.PcSyncViewModel
import com.printmonitor.ui.viewmodel.SettingsViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 应用根 Composable：Scaffold（TopAppBar + NavigationBar + SnackbarHost）+ NavHost。
 *
 * 路由：
 *  - home / alerts / settings：底部导航三个一级页面（共享 TopAppBar + NavigationBar）；
 *  - add_device：添加设备（扫描 / 手动）；
 *  - device/{deviceId}：设备详情（任务 / 历史 / 时间线三个分段）。
 *
 * 改名、删除确认、测试提醒三个对话框在根部统一托管，Home 与详情页共用。
 */
@Composable
fun MonitorAppRoot(
    monitorViewModel: MonitorViewModel,
    settingsViewModel: SettingsViewModel,
    syncViewModel: PcSyncViewModel,
    addDeviceViewModelFactory: ViewModelProvider.Factory,
    appVersion: String,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val currentDestination = TopLevelDestination.entries.firstOrNull { it.route == currentRoute }

    val homeState by monitorViewModel.homeUiState.collectAsStateWithLifecycle()
    val detailState by monitorViewModel.detailUiState.collectAsStateWithLifecycle()
    val testAlert by monitorViewModel.testAlert.collectAsStateWithLifecycle()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val syncState by syncViewModel.syncState.collectAsStateWithLifecycle()
    val syncUi by syncViewModel.uiState.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    // ---- 后台常驻状态与引导 ----
    var bgStatus by remember { mutableStateOf(BackgroundKeeper.status(context)) }
    var showBgGuide by rememberSaveable { mutableStateOf(false) }
    var bgPermissionRequested by rememberSaveable { mutableStateOf(false) }
    val serviceRunning by MonitorService.runningState.collectAsStateWithLifecycle()
    val bgPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        bgPermissionRequested = !granted
        bgStatus = BackgroundKeeper.status(context)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                bgStatus = BackgroundKeeper.status(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(serviceRunning) {
        bgStatus = BackgroundKeeper.status(context)
    }
    // 首次启动（或尚未关闭引导）且后台常驻未就绪时，自动弹出引导；关闭后不再每次启动打扰（主页保留提醒横幅）。
    LaunchedEffect(Unit) {
        bgStatus = BackgroundKeeper.status(context)
        if (!BackgroundKeeper.isGuideDismissed(context) && !bgStatus.isReady) {
            showBgGuide = true
        }
    }
    val dismissBgGuide: () -> Unit = {
        showBgGuide = false
        BackgroundKeeper.markGuideDismissed(context)
        bgStatus = BackgroundKeeper.status(context)
    }

    var renameTarget by remember { mutableStateOf<DeviceUiModel?>(null) }
    var deleteTarget by remember { mutableStateOf<DeviceUiModel?>(null) }

    // 首页顶栏「测试提醒」：Android 13+ 未授权时先请求通知权限，结果回来后（无论是否授权）都发测试提醒
    // （应用内弹窗照常显示；系统通知与提示音由 NotifierImpl 处理）。设置页有独立的权限提示与请求入口。
    val testPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        monitorViewModel.sendTestAlert()
    }
    val onTestAlert: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsGranted(context)) {
            testPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            monitorViewModel.sendTestAlert()
        }
    }

    // 一次性提示（改名/删除/已读/测试提醒失败等）：新消息直接顶掉旧 Snackbar。
    LaunchedEffect(monitorViewModel) {
        monitorViewModel.messages.collectLatest { text ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message = text, duration = SnackbarDuration.Short)
        }
    }

    // 电脑配对 / 断开的一次性提示（成功、被拒绝、超时等）。
    LaunchedEffect(syncViewModel) {
        syncViewModel.messages.collectLatest { text ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message = text, duration = SnackbarDuration.Short)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            AppTopBar(
                currentRoute = currentRoute,
                currentDestination = currentDestination,
                detailTitle = detailState.device?.displayName,
                hasDetailDevice = detailState.device != null,
                hasAlerts = homeState.alerts.isNotEmpty(),
                onBack = { navController.popBackStack() },
                onAddDevice = { navController.navigate(Routes.ADD_DEVICE) { launchSingleTop = true } },
                onTestAlert = onTestAlert,
                onAckAll = monitorViewModel::acknowledgeAllAlerts,
                onRefreshDetail = monitorViewModel::refreshDetail,
                onRenameDetail = { detailState.device?.let { renameTarget = it } },
                onDeleteDetail = { detailState.device?.let { deleteTarget = it } },
            )
        },
        bottomBar = {
            if (currentDestination != null) {
                MonitorBottomBar(
                    current = currentDestination,
                    activeAnomalyCount = homeState.activeAnomalyCount,
                    onSelect = { destination ->
                        navController.navigate(destination.route) {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.HOME,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            composable(Routes.HOME) {
                HomeScreen(
                    state = homeState,
                    onOpenDevice = { deviceId -> navController.navigate(Routes.deviceDetail(deviceId)) },
                    onAddDevice = { navController.navigate(Routes.ADD_DEVICE) { launchSingleTop = true } },
                    onOpenAlerts = { navController.navigate(Routes.ALERTS) { launchSingleTop = true } },
                    onClearLogs = monitorViewModel::clearLogs,
                    onRenameDevice = { renameTarget = it },
                onDeleteDevice = { deleteTarget = it },
                backgroundStatus = bgStatus,
                onOpenBackgroundGuide = { showBgGuide = true },
                modifier = Modifier.fillMaxSize(),
            )
            }

            composable(Routes.ALERTS) {
                AlertsScreen(
                    alerts = homeState.alerts,
                    activeCount = homeState.activeAnomalyCount,
                    onAcknowledge = monitorViewModel::acknowledgeAlert,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Routes.SETTINGS) {
                SettingsScreen(
                    settings = settings,
                    appVersion = appVersion,
                    syncState = syncState,
                    syncUi = syncUi,
                    onSyncHostChange = syncViewModel::setHost,
                    onSyncPortChange = syncViewModel::setPort,
                    onSyncPair = syncViewModel::pair,
                    onSyncUnpair = syncViewModel::unpair,
                    onSyncClearMessage = syncViewModel::clearMessage,
                    onThemeModeChange = settingsViewModel::setThemeMode,
                    onDynamicColorChange = settingsViewModel::setDynamicColor,
                    onSoundEnabledChange = settingsViewModel::setSoundEnabled,
                    onSoundRepeatChange = settingsViewModel::setSoundRepeat,
                    onRunAtStartupChange = settingsViewModel::setRunAtStartup,
                    onSendTestAlert = monitorViewModel::sendTestAlert,
                    backgroundStatus = bgStatus,
                    onOpenBackgroundGuide = { showBgGuide = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Routes.ADD_DEVICE) {
                val addViewModel: AddDeviceViewModel = viewModel(factory = addDeviceViewModelFactory)
                val addState by addViewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(addState.addedCount) {
                    if (addState.addedCount > 0) {
                        val count = addState.addedCount
                        // 先清零，避免旋转屏幕等配置变更后重复触发返回与提示。
                        addViewModel.consumeAdded()
                        monitorViewModel.refreshDevices()
                        navController.popBackStack()
                        // 用根部作用域弹提示：返回后本组合项会销毁，LaunchedEffect 会被取消。
                        scope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                message = context.getString(R.string.msg_added_devices, count),
                                duration = SnackbarDuration.Short,
                            )
                        }
                    }
                }

                AddDeviceScreen(
                    state = addState,
                    onBack = { navController.popBackStack() },
                    onModeChange = addViewModel::setMode,
                    onScan = addViewModel::scan,
                    onToggleDiscovered = addViewModel::toggleDiscovered,
                    onSelectAll = { addViewModel.setAllSelected(true) },
                    onClearSelection = { addViewModel.setAllSelected(false) },
                    onAccessCodeChange = addViewModel::updateAccessCode,
                    onRowMacChange = addViewModel::updateRowMac,
                    onConfirmScan = addViewModel::confirmScanSelection,
                    onManualBrandChange = addViewModel::setManualBrand,
                    onManualHostChange = addViewModel::setManualHost,
                    onManualPortChange = addViewModel::setManualPort,
                    onManualMacChange = addViewModel::setManualMac,
                    onManualAccessCodeChange = addViewModel::setManualAccessCode,
                    onManualNameChange = addViewModel::setManualDisplayName,
                    onTestManual = addViewModel::testManualConnection,
                    onSubmitManual = addViewModel::submitManual,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(
                route = Routes.DEVICE_DETAIL,
                arguments = listOf(navArgument(Routes.ARG_DEVICE_ID) { type = NavType.StringType }),
            ) { entry ->
                val deviceId = entry.arguments?.getString(Routes.ARG_DEVICE_ID).orEmpty()
                LaunchedEffect(deviceId) {
                    monitorViewModel.openDetail(deviceId)
                }
                DisposableEffect(deviceId) {
                    onDispose { monitorViewModel.closeDetail() }
                }
                DeviceDetailScreen(
                    state = detailState,
                    onBack = { navController.popBackStack() },
                    onSegmentChange = monitorViewModel::selectSegment,
                    onViewAllHistory = { monitorViewModel.selectSegment(DetailSegment.History) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    // ---- 全局对话框：改名 / 删除确认 / 测试提醒 ----
    renameTarget?.let { device ->
        RenameDeviceDialog(
            currentName = device.displayName,
            onConfirm = { newName ->
                renameTarget = null
                monitorViewModel.renameDevice(device.id, newName)
            },
            onDismiss = { renameTarget = null },
        )
    }

    deleteTarget?.let { device ->
        DeleteDeviceDialog(
            deviceName = device.displayName,
            isPrinting = device.isBusy,
            onConfirm = {
                deleteTarget = null
                val onDetail = currentRoute == Routes.DEVICE_DETAIL
                monitorViewModel.deleteDevice(device.id)
                if (onDetail) {
                    navController.popBackStack()
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    testAlert?.let { alert ->
        TestAlertDialog(
            alert = alert,
            onDismiss = monitorViewModel::dismissTestAlert,
        )
    }

    if (showBgGuide) {
        BackgroundGuideDialog(
            status = bgStatus,
            permissionRequested = bgPermissionRequested,
            onAllowNotifications = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    bgPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onOpenNotificationSettings = { BackgroundKeeper.openNotificationSettings(context) },
            onOpenBatteryOptimization = { BackgroundKeeper.openIgnoreBatteryOptimization(context) },
            onOpenAutostartSettings = { BackgroundKeeper.openAutostartSettings(context) },
            onStartMonitorService = {
                BackgroundKeeper.startMonitorService(context)
                bgStatus = BackgroundKeeper.status(context)
            },
            onDismiss = dismissBgGuide,
        )
    }
}

// ============================================================================
// 顶栏
// ============================================================================

@Composable
private fun AppTopBar(
    currentRoute: String?,
    currentDestination: TopLevelDestination?,
    detailTitle: String?,
    hasDetailDevice: Boolean,
    hasAlerts: Boolean,
    onBack: () -> Unit,
    onAddDevice: () -> Unit,
    onTestAlert: () -> Unit,
    onAckAll: () -> Unit,
    onRefreshDetail: () -> Unit,
    onRenameDetail: () -> Unit,
    onDeleteDetail: () -> Unit,
) {
    val backDescription = stringResource(R.string.cd_back)

    when {
        currentRoute == Routes.ADD_DEVICE -> TopAppBar(
            title = { Text(text = stringResource(R.string.add_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = backDescription,
                    )
                }
            },
        )

        currentRoute == Routes.DEVICE_DETAIL -> TopAppBar(
            title = {
                Text(
                    text = detailTitle ?: stringResource(R.string.detail_title_fallback),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = backDescription,
                    )
                }
            },
            actions = {
                if (hasDetailDevice) {
                    IconButton(onClick = onRefreshDetail) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.detail_refresh),
                        )
                    }
                    IconButton(onClick = onRenameDetail) {
                        Icon(
                            imageVector = Icons.Filled.Edit,
                            contentDescription = stringResource(R.string.cd_rename_device),
                        )
                    }
                    IconButton(onClick = onDeleteDetail) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.cd_delete_device),
                        )
                    }
                }
            },
        )

        currentDestination == TopLevelDestination.Devices -> TopAppBar(
            title = { Text(text = stringResource(R.string.app_name)) },
            actions = {
                IconButton(onClick = onTestAlert) {
                    Icon(
                        imageVector = Icons.Filled.Notifications,
                        contentDescription = stringResource(R.string.cd_send_test_alert),
                    )
                }
                IconButton(onClick = onAddDevice) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.cd_add_device),
                    )
                }
            },
        )

        currentDestination == TopLevelDestination.Alerts -> TopAppBar(
            title = { Text(text = stringResource(R.string.alerts_title)) },
            actions = {
                val ackAllDescription = stringResource(R.string.cd_ack_all)
                TextButton(
                    onClick = onAckAll,
                    enabled = hasAlerts,
                    modifier = Modifier.semantics { contentDescription = ackAllDescription },
                ) {
                    Text(text = stringResource(R.string.alerts_ack_all))
                }
            },
        )

        currentDestination == TopLevelDestination.Settings -> TopAppBar(
            title = { Text(text = stringResource(R.string.settings_title)) },
        )

        else -> Unit
    }
}

// ============================================================================
// 底部导航
// ============================================================================

@Composable
private fun MonitorBottomBar(
    current: TopLevelDestination,
    activeAnomalyCount: Int,
    onSelect: (TopLevelDestination) -> Unit,
) {
    val unreadDescription = stringResource(R.string.cd_nav_alerts_unread, activeAnomalyCount)

    NavigationBar {
        TopLevelDestination.entries.forEach { destination ->
            val selected = destination == current
            val isAlerts = destination == TopLevelDestination.Alerts
            val showBadge = isAlerts && activeAnomalyCount > 0

            val itemModifier = if (showBadge) {
                Modifier.semantics { contentDescription = unreadDescription }
            } else {
                Modifier
            }

            NavigationBarItem(
                selected = selected,
                onClick = { if (!selected) onSelect(destination) },
                icon = {
                    if (showBadge) {
                        BadgedBox(
                            badge = {
                                Badge {
                                    Text(
                                        text = if (activeAnomalyCount > 99) "99+" else activeAnomalyCount.toString()
                                    )
                                }
                            },
                        ) {
                            Icon(imageVector = destination.icon, contentDescription = null)
                        }
                    } else {
                        Icon(imageVector = destination.icon, contentDescription = null)
                    }
                },
                label = { Text(text = stringResource(destination.labelRes)) },
                modifier = itemModifier,
            )
        }
    }
}

// ============================================================================
// 路由与一级页面
// ============================================================================

private object Routes {
    const val HOME = "home"
    const val ALERTS = "alerts"
    const val SETTINGS = "settings"
    const val ADD_DEVICE = "add_device"
    const val DEVICE_DETAIL = "device/{deviceId}"
    const val ARG_DEVICE_ID = "deviceId"

    fun deviceDetail(deviceId: String): String = "device/$deviceId"
}

private enum class TopLevelDestination(
    val route: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    Devices(Routes.HOME, R.string.nav_devices, Icons.Filled.Home),
    Alerts(Routes.ALERTS, R.string.nav_alerts, Icons.Filled.Warning),
    Settings(Routes.SETTINGS, R.string.nav_settings, Icons.Filled.Settings),
}
