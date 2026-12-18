// 测试假实现（对应 C# Fakes.cs）。全部内存实现，供 MonitorService 单测用。
package com.printmonitor.monitor

import com.printmonitor.model.AdapterFactory
import com.printmonitor.model.CredentialStore
import com.printmonitor.model.Device
import com.printmonitor.model.DeviceRegistry
import com.printmonitor.model.Notification
import com.printmonitor.model.Notifier
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.PrinterAdapter
import com.printmonitor.model.PrinterStatus
import com.printmonitor.model.StateStore
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** 收集通知的假 Notifier。 */
class FakeNotifier : Notifier {
    @Volatile
    var throwOnShow: Exception? = null

    private val lock = Any()
    private val itemsInternal = mutableListOf<Notification>()

    val items: List<Notification> get() = synchronized(lock) { itemsInternal.toList() }

    fun clear() = synchronized(lock) { itemsInternal.clear() }

    override suspend fun show(notification: Notification) {
        throwOnShow?.let { throw it }
        synchronized(lock) { itemsInternal.add(notification) }
    }
}

/** 内存版设备清单。 */
class FakeDeviceRegistry(vararg devices: Device) : DeviceRegistry {
    private val lock = Any()
    private var devicesInternal = devices.toList()

    val snapshot: List<Device> get() = synchronized(lock) { devicesInternal.toList() }

    override suspend fun load(): List<Device> = synchronized(lock) { devicesInternal.toList() }

    override suspend fun save(devices: List<Device>) {
        synchronized(lock) { devicesInternal = devices.toList() }
    }
}

/** 内存版凭证存储（主键大小写不敏感）。 */
class FakeCredentialStore : CredentialStore {
    private val secrets = HashMap<String, String>()

    override suspend fun get(deviceId: String): String? = secrets[deviceId.uppercase()]

    override suspend fun set(deviceId: String, secret: String?) {
        if (secret == null) {
            secrets.remove(deviceId.uppercase())
        } else {
            secrets[deviceId.uppercase()] = secret
        }
    }

    override suspend fun delete(deviceId: String) {
        secrets.remove(deviceId.uppercase())
    }
}

/** 内存版状态存储。 */
class FakeStateStore(vararg states: PersistedJobState) : StateStore {
    private val lock = Any()
    private val statesInternal = HashMap<String, PersistedJobState>()

    init {
        states.forEach { statesInternal[it.deviceId.uppercase()] = it }
    }

    var saveCount = 0
        private set

    fun peek(deviceId: String): PersistedJobState? = synchronized(lock) { statesInternal[deviceId.uppercase()] }

    override suspend fun get(deviceId: String): PersistedJobState? = synchronized(lock) { statesInternal[deviceId.uppercase()] }

    override suspend fun save(state: PersistedJobState) {
        synchronized(lock) {
            statesInternal[state.deviceId.uppercase()] = state
            saveCount++
        }
    }
}

/**
 * 可控的假适配器：手动推送状态，可配置启动异常 / 阻塞 / 首帧。
 * statusChanged / errors 用带缓冲的 Channel 承载，避免 start() 期间同步发出的首帧在收集者订阅前丢失。
 */
class FakeAdapter(device: Device, val secret: String?) : PrinterAdapter {
    override val deviceId: String = device.id

    override var isConnected: Boolean = false
        private set

    var started = false
        private set

    var stopped = false
        private set

    var startException: Exception? = null
    var blockOnStart = false
    var firstStatus: PrinterStatus? = null

    private val statusChannel = Channel<PrinterStatus>(Channel.BUFFERED)
    override val statusChanged: Flow<PrinterStatus> = statusChannel.receiveAsFlow()

    private val errorChannel = Channel<String>(Channel.BUFFERED)
    override val errors: Flow<String> = errorChannel.receiveAsFlow()

    override suspend fun start() {
        started = true
        if (blockOnStart) {
            awaitCancellation()
        }
        startException?.let { throw it }
        isConnected = true
        firstStatus?.let { push(it) }
    }

    override suspend fun stop() {
        stopped = true
        isConnected = false
    }

    fun push(status: PrinterStatus) {
        statusChannel.trySend(status)
    }

    fun raiseError(message: String) {
        errorChannel.trySend(message)
    }
}

/** 假适配器工厂：记录创建过的适配器，可按设备配置行为。 */
class FakeAdapterFactory : AdapterFactory {
    private val lock = Any()
    private val createdInternal = mutableListOf<FakeAdapter>()

    /** 按设备主键配置适配器行为。 */
    val configure = HashMap<String, (FakeAdapter) -> Unit>()

    /** 创建时抛异常的设备主键。 */
    val throwOnCreate = HashSet<String>()

    val created: List<FakeAdapter> get() = synchronized(lock) { createdInternal.toList() }

    fun last(deviceId: String): FakeAdapter? =
        created.lastOrNull { it.deviceId.equals(deviceId, ignoreCase = true) }

    override fun create(device: Device, secret: String?): PrinterAdapter {
        if (throwOnCreate.contains(device.id)) {
            throw IllegalStateException("工厂无法为 ${device.id} 创建适配器")
        }

        val adapter = FakeAdapter(device, secret)
        configure[device.id]?.invoke(adapter)

        synchronized(lock) { createdInternal.add(adapter) }
        return adapter
    }
}
