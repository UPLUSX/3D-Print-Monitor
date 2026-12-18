// 跨模块接口契约（对应 Contracts.cs 中的 I* 接口）。冻结后不得改签名。
package com.printmonitor.model

import kotlinx.coroutines.flow.Flow

/** 单台打印机的只读连接适配器。绝不下发任何控制指令。 */
interface PrinterAdapter {
    val deviceId: String
    val isConnected: Boolean

    /** 每次状态变化发出一次。断线时先发一条 state=Offline 的状态。 */
    val statusChanged: Flow<PrinterStatus>

    /** 诊断信息（连接失败原因、重连提示等）。 */
    val errors: Flow<String>

    suspend fun start()
    suspend fun stop()
}

/** 按品牌创建适配器。secret 为访问码等凭证；创想与快造传 null。 */
interface AdapterFactory {
    fun create(device: Device, secret: String?): PrinterAdapter
}

interface DeviceRegistry {
    suspend fun load(): List<Device>
    suspend fun save(devices: List<Device>)
}

interface CredentialStore {
    suspend fun get(deviceId: String): String?
    suspend fun set(deviceId: String, secret: String?)
    suspend fun delete(deviceId: String)
}

interface StateStore {
    suspend fun get(deviceId: String): PersistedJobState?
    suspend fun save(state: PersistedJobState)
}

/** 界面层实现：系统通知 + 提示音。 */
interface Notifier {
    suspend fun show(notification: Notification)
}

interface DiscoveryService {
    /** SSDP 监听 + 可选网段端口扫描，返回合并结果。 */
    suspend fun scan(cidr: String? = null, ssdpTimeoutMs: Long = 5000): List<DiscoveredDevice>

    /** 通过 ARP 表把 IP 解析成 MAC（大写带冒号）。 */
    suspend fun resolveMac(ip: String): String?

    /** 读取 Bambu Studio 配置里的访问码，返回 序列号 -> 访问码。 */
    suspend fun readBambuStudioAccessCodes(): Map<String, String>
}

/** 监控总控：管理全部设备的连接、状态机与通知。 */
interface MonitorService {
    val devices: List<Device>
    val statusUpdated: Flow<PrinterStatus>
    val eventRaised: Flow<PrinterEvent>
    /** 运行日志，界面展示用。 */
    val diagnostic: Flow<String>

    suspend fun start()
    suspend fun stop()
    suspend fun addOrUpdateDevice(device: Device, secret: String? = null)
    suspend fun removeDevice(deviceId: String)

    /** 临时连一次并返回首帧状态，用于"测试连接"。超时返回 null。 */
    suspend fun testDevice(device: Device, secret: String?, timeoutMs: Long): PrinterStatus?

    suspend fun reload()
}

interface TaskHistoryStore {
    /** 某台设备最近任务，按开始时间倒序。 */
    suspend fun getRecent(deviceId: String, maxCount: Int = 20): List<TaskRecord>

    /** 全部设备最近任务，按开始时间倒序。 */
    suspend fun getAllRecent(maxCount: Int = 50): List<TaskRecord>

    /** 同 deviceId + taskKey 的记录会被覆盖。 */
    suspend fun appendOrUpdate(record: TaskRecord)
}

interface StateTransitionLog {
    suspend fun append(transition: StateTransition)
    suspend fun getRecent(deviceId: String, maxCount: Int = 50): List<StateTransition>
}
