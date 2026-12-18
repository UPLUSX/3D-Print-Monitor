package com.printmonitor

import android.app.Application
import android.content.Context
import android.os.Build
import com.printmonitor.adapters.DefaultAdapterFactory
import com.printmonitor.discovery.DefaultDiscoveryService
import com.printmonitor.model.AdapterFactory
import com.printmonitor.model.CredentialStore
import com.printmonitor.model.DeviceRegistry
import com.printmonitor.model.DiscoveryService
import com.printmonitor.model.MonitorService
import com.printmonitor.model.Notifier
import com.printmonitor.model.StateStore
import com.printmonitor.model.StateTransitionLog
import com.printmonitor.model.TaskHistoryStore
import com.printmonitor.monitor.MonitorServiceImpl
import com.printmonitor.monitor.NotifierImpl
import com.printmonitor.storage.JsonDeviceRegistry
import com.printmonitor.storage.JsonStateStore
import com.printmonitor.storage.JsonStateTransitionLog
import com.printmonitor.storage.JsonTaskHistoryStore
import com.printmonitor.storage.KeystoreCredentialStore
import com.printmonitor.sync.AlertSyncCoordinator
import com.printmonitor.sync.DirectMonitorControl
import com.printmonitor.sync.JsonPendingAckStore
import com.printmonitor.sync.KeystorePcTokenStore
import com.printmonitor.sync.OkHttpPcSyncTransport
import com.printmonitor.sync.PcSyncClient
import com.printmonitor.sync.PcSyncManager
import com.printmonitor.sync.SyncLocalSettings
import com.printmonitor.sync.SyncModeController
import com.printmonitor.sync.SyncSessionHolder
import com.printmonitor.ui.settings.SettingsRepository
import com.printmonitor.ui.settings.SharedPreferencesSettingsRepository
import com.printmonitor.ui.viewmodel.MonitorRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application：创建 [AppContainer] 并在监控服务启动之前开始订阅监控热流。
 *
 * 前台服务 MonitorService（manifest 声明 .monitor.MonitorService）由 MainActivity /
 * BootCompletedReceiver 通过 ContextCompat.startForegroundService 拉起，服务内部调用
 * AppContainer.startMonitoring()/stopMonitoring()：前者启动 PC 同步总控（未配对则直连），
 * 后者停止同步与直连监控。
 */
class PrintMonitorApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)

        // statusUpdated / eventRaised 是无 replay 的热流：必须在直连监控 start() 之前
        // 完成订阅（MonitorRepository 的 init 里启动收集），否则会漏掉启动期的状态与事件。
        // 同时 PC 同步日志/状态/警报也在这里开始收集。
        // Application.onCreate 先于 MainActivity.startForegroundService 与 BootCompletedReceiver 执行。
        container.ensureMonitorCollection()
    }
}

/**
 * 依赖注入容器（简单手写 DI）。**唯一**创建具体实现的地方；ViewModel / 界面只依赖
 * model/Interfaces.kt 中的接口、ui/settings 的 SettingsRepository 与 sync 包的门面。
 *
 * 具体实现（committed by lead，按冻结 DI 清单接线）：
 *  - deviceRegistry   = JsonDeviceRegistry(storageDir)                       [com.printmonitor.storage]
 *  - stateStore       = JsonStateStore(storageDir)                           [com.printmonitor.storage]
 *  - transitionLog    = JsonStateTransitionLog(storageDir)                   [com.printmonitor.storage]
 *  - taskHistoryStore = JsonTaskHistoryStore(storageDir)                    [com.printmonitor.storage]
 *  - credentialStore  = KeystoreCredentialStore(appContext)                  [com.printmonitor.storage]
 *  - adapterFactory   = DefaultAdapterFactory(appContext)                    [com.printmonitor.adapters]
 *  - discoveryService = DefaultDiscoveryService(appContext)                  [com.printmonitor.discovery]
 *  - notifier         = NotifierImpl(appContext)                             [com.printmonitor.monitor]
 *  - monitor          = MonitorServiceImpl(adapterFactory, deviceRegistry, credentialStore,
 *                          stateStore, taskHistoryStore, transitionLog, notifier)
 *                          [com.printmonitor.monitor，构造签名已与 MonitorServiceImpl.kt 核对一致]
 *
 * 局域网同步（增量功能，默认关闭直到用户配对）：
 *  - pcSyncManager  = PcSyncManager + PcSyncClient（OkHttp）+ KeystorePcTokenStore +
 *                     SyncModeController + AlertSyncCoordinator                  [com.printmonitor.sync]
 *  - PC 在线且已配对时由 pcSyncManager 停止 monitor（直连）；PC 不可用时恢复 monitor。
 */
class AppContainer(context: Context) {

    val appContext: Context = context.applicationContext

    /** 统一数据目录：filesDir/printmonitor（与 storage 的 StorageDirectories 语义一致）。 */
    val storageDir: File = File(appContext.filesDir, "printmonitor")

    /** 应用级作用域（主线程）：承载监控热流收集与设置状态；AppContainer 与进程同生命周期。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 同步层作用域（后台线程）：PC 同步的 WS/HTTP 重连与队列持久化。 */
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ========================================================================
    // ↓↓↓ lead 接线区：按冻结 DI 清单把 leadPending(...) 替换为对应构造函数 ↓↓↓
    // ========================================================================
    val deviceRegistry: DeviceRegistry = JsonDeviceRegistry(storageDir)
    val stateStore: StateStore = JsonStateStore(storageDir)
    val transitionLog: StateTransitionLog = JsonStateTransitionLog(storageDir)
    val taskHistoryStore: TaskHistoryStore = JsonTaskHistoryStore(storageDir)
    val credentialStore: CredentialStore = KeystoreCredentialStore(appContext)
    val adapterFactory: AdapterFactory = DefaultAdapterFactory(appContext)
    val discoveryService: DiscoveryService = DefaultDiscoveryService(appContext)
    private val notifierImpl: NotifierImpl = NotifierImpl(appContext)
    val notifier: Notifier = notifierImpl
    val monitor: MonitorService = MonitorServiceImpl(
        adapterFactory = adapterFactory,
        registry = deviceRegistry,
        credentials = credentialStore,
        stateStore = stateStore,
        history = taskHistoryStore,
        transitionLog = transitionLog,
        notifier = notifier,
    )
    // ========================================================================
    // ↑↑↑ lead 接线区结束 ↑↑↑
    // ========================================================================

    /**
     * 设置仓库：SharedPreferences 文件 `printmonitor_settings`（MODE_PRIVATE）。
     * NotifierImpl 读取同一个文件（key 见 AppSettingsKeys），用于提示音开关 / 循环次数。
     */
    val settingsRepository: SettingsRepository = SharedPreferencesSettingsRepository(appContext)

    /** 应用版本号（关于页展示，来自 PackageManager）。 */
    val appVersion: String = readAppVersion(appContext)

    // ========================================================================
    // 局域网同步（PC ↔ Android，协议 v1）接线
    // ========================================================================

    /** 非敏感本地同步偏好：本地 deviceId（§2）与上次 PC 地址。 */
    val syncLocalSettings: SyncLocalSettings = SyncLocalSettings(appContext)

    /** 配对会话共享持有者：PcSyncManager 写入、AlertSyncCoordinator 读取。 */
    private val syncSessionHolder: SyncSessionHolder = SyncSessionHolder()

    /** 令牌 + PC 地址（Keystore 加密存储，不写明文）。 */
    private val pcTokenStore: KeystorePcTokenStore = KeystorePcTokenStore(appContext)

    /** OkHttp 传输（HTTP + WebSocket）。 */
    private val pcTransport: OkHttpPcSyncTransport = OkHttpPcSyncTransport()

    /** 协议 v1 客户端（§2–§6）。 */
    private val pcSyncClient: PcSyncClient = PcSyncClient(
        http = pcTransport,
        sockets = pcTransport,
    )

    /** §9 模式切换状态机（连续 2 次心跳失败 → 直连；PC 恢复 → PC）。 */
    private val syncModeController: SyncModeController = SyncModeController()

    /** 直连监控开关：PC 模式停止 monitor，直连模式恢复 monitor。 */
    private val directMonitorControl: DirectMonitorControl = object : DirectMonitorControl {
        override suspend fun start() {
            monitor.start()
        }

        override suspend fun stop() {
            monitor.stop()
        }
    }

    /** 设备名称（配对时展示在 PC 确认窗上，§2）。 */
    private val deviceName: String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android 手机"

    /**
     * §4/§5/§7 警报协调器：本端确认 → ack（失败入队补交）；收到 alert.acked → 移除并停音；
     * 新警报 → 通知 + 提示音。
     */
    private val alertSyncCoordinator: AlertSyncCoordinator = AlertSyncCoordinator(
        scope = syncScope,
        client = pcSyncClient,
        notifier = notifierImpl,
        pendingStore = JsonPendingAckStore(File(storageDir, "sync_pending_acks.json")),
        sessionProvider = { syncSessionHolder.session },
        onUnauthorized = { expected -> syncScope.launch { pcSyncManagerInternal?.onUnauthorizedFromAck(expected) } },
        onLog = { message -> pcSyncManagerInternal?.appendLog(message) },
    )

    private var pcSyncManagerInternal: PcSyncManager? = null

    /** PC 同步总控：配对 / 快照 / WS / 模式切换 / 快照设备与访问码落盘。 */
    val pcSyncManager: PcSyncManager
        get() = pcSyncManagerInternal ?: error("PC 同步组件尚未初始化。")

    init {
        pcSyncManagerInternal = PcSyncManager(
            client = pcSyncClient,
            tokenStore = pcTokenStore,
            modeController = syncModeController,
            alertCoordinator = alertSyncCoordinator,
            directMonitor = directMonitorControl,
            deviceRegistry = deviceRegistry,
            credentials = credentialStore,
            sessionHolder = syncSessionHolder,
            deviceId = syncLocalSettings.deviceId,
            deviceName = deviceName,
            appVersion = appVersion,
            scope = syncScope,
        )
        // 通知「知道了」/ 划掉通知 → 本端确认（§4 ack；失败入队，重连后 §5 补交）。
        notifierImpl.setAlertAckListener { alertId ->
            pcSyncManagerInternal?.acknowledgeAlertFromNotification(alertId)
        }
    }

    /**
     * 应用级数据仓库：组合设备列表、异常中心、运行日志，并把直连与 PC 同步热流转成 StateFlow。
     * lazy 保证首次访问时（Application.onCreate 里）才启动订阅。
     */
    val monitorRepository: MonitorRepository by lazy {
        MonitorRepository(
            monitor = monitor,
            credentialStore = credentialStore,
            scope = appScope,
            pcSync = pcSyncManager,
        )
    }

    /** 在服务调用监控 start() 之前调用：触发 monitorRepository 订阅各条热流。 */
    fun ensureMonitorCollection() {
        monitorRepository
    }

    /**
     * 前台服务启动时调用：启动 PC 同步总控（读取配对会话；未配对则直连，已配对则拉快照并连 WS）。
     * 直连监控的启停由 PcSyncManager 按 §9 模式切换决定（PC 模式停止直连）。
     */
    suspend fun startMonitoring() {
        try {
            pcSyncManager.start()
        } catch (t: Throwable) {
            // 同步层启动失败不能影响直连监控：兜底启动直连。
            try {
                monitor.start()
            } catch (_: Throwable) {
                // 忽略，由监控自身诊断日志记录。
            }
        }
    }

    /** 前台服务销毁时调用：停止 PC 同步与直连监控（保留配对会话与离线已读队列）。 */
    suspend fun stopMonitoring() {
        try {
            pcSyncManager.stop()
        } catch (_: Throwable) {
            // 忽略。
        }
        try {
            monitor.stop()
        } catch (_: Throwable) {
            // 忽略。
        }
    }

    @Suppress("DEPRECATION")
    private fun readAppVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
    } catch (_: Throwable) {
        "1.0.0"
    }
}
