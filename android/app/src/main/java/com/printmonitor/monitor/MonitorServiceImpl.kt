// 从 C# src/PrintMonitor.Monitoring/MonitorService.cs 逐行移植。
// 监控总控：每台 Enabled 的设备一个适配器 + 一个状态机，
// 状态机事件 → NotificationAggregator → Notifier。
package com.printmonitor.monitor

import com.printmonitor.model.AdapterFactory
import com.printmonitor.model.Brands
import com.printmonitor.model.CredentialStore
import com.printmonitor.model.Device
import com.printmonitor.model.DeviceRegistry
import com.printmonitor.model.JobState
import com.printmonitor.model.MonitorService
import com.printmonitor.model.Notifier
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.PrinterAdapter
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
import com.printmonitor.model.StateStore
import com.printmonitor.model.StateTransition
import com.printmonitor.model.StateTransitionLog
import com.printmonitor.model.TaskHistoryStore
import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.util.Locale

/**
 * 单台设备的异常只影响它自己。
 *
 * 冻结签名（lead）：
 * ```
 * MonitorServiceImpl(
 *     adapterFactory: AdapterFactory,
 *     registry: DeviceRegistry,
 *     credentials: CredentialStore,
 *     stateStore: StateStore,
 *     history: TaskHistoryStore,
 *     transitionLog: StateTransitionLog,
 *     notifier: Notifier,
 * ) : MonitorService
 * ```
 */
class MonitorServiceImpl(
    private val adapterFactory: AdapterFactory,
    private val registry: DeviceRegistry,
    private val credentials: CredentialStore,
    private val stateStore: StateStore,
    private val history: TaskHistoryStore,
    private val transitionLog: StateTransitionLog,
    notifier: Notifier,
) : MonitorService {

    // 服务级协程作用域：设备适配器的 start() 与状态/错误流的收集都在这里跑。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // 任务记录与状态时间线的写入串成一条后台链：保证先后顺序，且绝不阻塞监控主流程。
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val writeLock = Any()
    private var writeTail: Deferred<Unit> = CompletableDeferred(Unit)

    private val gate = Mutex()
    private val runtimes = mutableMapOf<String, DeviceRuntime>()
    private val devicesLock = Any()
    private var devicesList: List<Device> = emptyList()

    private var started = false
    private var disposed = false

    private val aggregator = NotificationAggregator(
        notifier = notifier,
        displayNameResolver = { id -> resolveDisplayName(id) },
        onError = { message -> raiseDiagnostic(message) },
        scope = scope,
    )

    private val _statusUpdated = MutableSharedFlow<PrinterStatus>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _eventRaised = MutableSharedFlow<PrinterEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _diagnostic = MutableSharedFlow<String>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val statusUpdated: Flow<PrinterStatus> = _statusUpdated.asSharedFlow()
    override val eventRaised: Flow<PrinterEvent> = _eventRaised.asSharedFlow()
    override val diagnostic: Flow<String> = _diagnostic.asSharedFlow()

    override val devices: List<Device>
        get() = synchronized(devicesLock) { devicesList.toList() }

    /** 聚合器（测试里可以直接 flush）。 */
    val aggregatorForTests: NotificationAggregator get() = aggregator

    override suspend fun start() {
        gate.withLock {
            if (started || disposed) {
                return
            }

            started = true

            val devices = registry.load()
            setDevices(devices)
            raiseDiagnostic("已加载 ${devices.size} 台设备，开始监控。")

            for (device in devices) {
                startDeviceCore(device)
            }
        }
    }

    override suspend fun stop() {
        gate.withLock {
            if (!started) {
                return
            }

            started = false
            for (id in runtimes.keys.toList()) {
                stopDeviceCore(id)
            }

            aggregator.flush()

            try {
                // 最后一次完成事件也要落盘；最多等 5 秒，超时不影响停止。
                withTimeout(5_000) { flushHistoryWrites() }
            } catch (ex: Exception) {
                raiseDiagnostic("等待任务记录写入时出错：${safeMessage(ex.message)}")
            }

            raiseDiagnostic("监控已停止。")
        }
    }

    override suspend fun addOrUpdateDevice(device: Device, secret: String?) {
        require(device.id.isNotBlank()) { "设备主键不能为空。" }

        gate.withLock {
            val devices = registry.load().toMutableList()
            val index = devices.indexOfFirst { it.id.equals(device.id, ignoreCase = true) }
            if (index >= 0) {
                devices[index] = device
            } else {
                devices.add(device)
            }

            registry.save(devices)

            if (secret != null) {
                // secret 为 null 表示"不改动已有凭证"；传空串表示清空。
                credentials.set(device.id, if (secret.isEmpty()) null else secret)
            }

            setDevices(devices)
            raiseDiagnostic("已保存设备 ${nameOf(device)}。")

            if (started) {
                stopDeviceCore(device.id)
                startDeviceCore(device)
            }
        }
    }

    override suspend fun removeDevice(deviceId: String) {
        require(deviceId.isNotBlank()) { "设备主键不能为空。" }

        gate.withLock {
            val devices = registry.load().filterNot { it.id.equals(deviceId, ignoreCase = true) }
            registry.save(devices)

            try {
                credentials.delete(deviceId)
            } catch (ex: Exception) {
                raiseDiagnostic("删除设备凭证失败：${safeMessage(ex.message)}")
            }

            try {
                // 抹掉持久化状态，避免设备重新加回来时被"漏报兜底"误报一次完成。
                stateStore.save(PersistedJobState(deviceId = deviceId, state = JobState.Unknown))
            } catch (ex: Exception) {
                raiseDiagnostic("清理设备状态失败：${safeMessage(ex.message)}")
            }

            setDevices(devices)
            stopDeviceCore(deviceId)
            raiseDiagnostic("已移除设备 $deviceId。")
        }
    }

    override suspend fun testDevice(device: Device, secret: String?, timeoutMs: Long): PrinterStatus? {
        var effectiveSecret = secret
        if (effectiveSecret == null) {
            try {
                effectiveSecret = credentials.get(device.id)
            } catch (ex: Exception) {
                raiseDiagnostic("读取设备凭证失败：${safeMessage(ex.message)}")
            }
        }

        val adapter = try {
            adapterFactory.create(device, effectiveSecret)
        } catch (ex: Exception) {
            raiseDiagnostic("测试连接 ${nameOf(device)} 失败：${safeMessage(ex.message, effectiveSecret)}")
            return null
        }

        val first = CompletableDeferred<PrinterStatus>()
        val collectorJob = scope.launch {
            try {
                adapter.statusChanged.collect { status -> first.complete(status) }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // 收集被取消（测试结束 / 正常停止）。
            }
        }

        return try {
            if (withTimeoutOrNull(timeoutMs) { adapter.start() } == null) {
                raiseDiagnostic("测试连接 ${nameOf(device)} 超时。")
                return null
            }

            val status = withTimeoutOrNull(timeoutMs) { first.await() }
            if (status == null) {
                raiseDiagnostic("测试连接 ${nameOf(device)} 超时（未收到状态）。")
                return null
            }

            raiseDiagnostic("测试连接 ${nameOf(device)} 成功：${describeStatus(status)}")
            status
        } catch (e: kotlinx.coroutines.CancellationException) {
            raiseDiagnostic("测试连接 ${nameOf(device)} 已取消。")
            null
        } catch (ex: Exception) {
            raiseDiagnostic("测试连接 ${nameOf(device)} 失败：${safeMessage(ex.message, effectiveSecret)}")
            null
        } finally {
            collectorJob.cancel()
            try {
                adapter.stop()
            } catch (_: Exception) {
                // 忽略。
            }
        }
    }

    override suspend fun reload() {
        gate.withLock {
            val devices = registry.load()
            setDevices(devices)

            if (!started) {
                raiseDiagnostic("已重新加载 ${devices.size} 台设备（监控未启动）。")
                return
            }

            // 清单里已经没有了 / 被停用的：停掉。
            for (id in runtimes.keys.toList()) {
                val stillThere = devices.any { it.enabled && it.id.equals(id, ignoreCase = true) }
                if (!stillThere) {
                    stopDeviceCore(id)
                }
            }

            // 新增的 / 配置变了的：重启。
            for (device in devices) {
                if (!device.enabled) {
                    continue
                }

                val runtime = runtimes[device.id]
                if (runtime != null && runtime.device == device) {
                    continue
                }

                stopDeviceCore(device.id)
                startDeviceCore(device)
            }

            raiseDiagnostic("已重新加载 ${devices.size} 台设备。")
        }
    }

    /** 释放资源（接口 MonitorService 无 dispose，这里提供给 AppContainer / 前台服务使用）。 */
    suspend fun dispose() {
        if (disposed) {
            return
        }

        disposed = true

        try {
            stop()
        } catch (ex: Exception) {
            raiseDiagnostic("停止监控时出错：${safeMessage(ex.message)}")
        }

        aggregator.dispose()
        scope.cancel()
        writerScope.cancel()
    }

    // ———————————————————————— 设备运行时 ————————————————————————

    private suspend fun startDeviceCore(device: Device) {
        val runtime = DeviceRuntime(device)
        runtimes[device.id] = runtime

        if (!device.enabled) {
            raiseDiagnostic("设备 ${nameOf(device)} 已停用，跳过连接。")
            return
        }

        var secret: String? = null
        try {
            secret = credentials.get(device.id)
        } catch (ex: Exception) {
            raiseDiagnostic("读取设备 ${nameOf(device)} 的凭证失败：${safeMessage(ex.message)}")
        }

        if (device.brand.equals(Brands.BAMBU, ignoreCase = true) && secret.isNullOrEmpty()) {
            raiseDiagnostic("设备 ${nameOf(device)}（拓竹）没有配置访问码，已跳过连接；请在设备设置里填写访问码。")
            return
        }

        var persisted: PersistedJobState? = null
        try {
            persisted = stateStore.get(device.id)
        } catch (ex: Exception) {
            raiseDiagnostic("读取设备 ${nameOf(device)} 的上次状态失败：${safeMessage(ex.message)}")
        }

        // 状态机先建好：后面创建适配器或连接失败时要靠它产出 Offline 事件。
        runtime.machine = JobStateMachine(device.id, persisted)

        val adapter = try {
            adapterFactory.create(device, secret)
        } catch (ex: Exception) {
            raiseDiagnostic("创建设备 ${nameOf(device)} 的适配器失败：${safeMessage(ex.message, secret)}")
            feedOffline(runtime, "创建适配器失败：${safeMessage(ex.message, secret)}")
            return
        }

        runtime.secret = secret
        runtime.adapter = adapter

        runtime.runJob = scope.launch {
            runDevice(runtime, adapter)
        }
    }

    private suspend fun runDevice(runtime: DeviceRuntime, adapter: PrinterAdapter) {
        supervisorScope {
            launch { adapter.statusChanged.collect { onStatusChanged(runtime, it) } }
            launch { adapter.errors.collect { onAdapterError(runtime, it) } }

            // 让两个收集协程先订阅，避免 start() 期间同步发出的首帧状态丢失。
            kotlinx.coroutines.yield()

            try {
                adapter.start()
                if (!runtime.stopped) {
                    raiseDiagnostic("设备 ${nameOf(runtime.device)} 已连接。")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 正常停止。
            } catch (ex: Exception) {
                if (runtime.stopped) {
                    return@supervisorScope
                }

                raiseDiagnostic("设备 ${nameOf(runtime.device)} 连接失败：${safeMessage(ex.message, runtime.secret)}")
                feedOffline(runtime, "连接失败：${safeMessage(ex.message, runtime.secret)}")
            }
        }
    }

    private suspend fun stopDeviceCore(deviceId: String) {
        val runtime = runtimes.remove(deviceId) ?: return
        runtime.stopped = true

        val job = runtime.runJob
        runtime.runJob = null
        if (job != null) {
            job.cancel()
        }

        val adapter = runtime.adapter
        runtime.adapter = null

        if (adapter != null) {
            try {
                adapter.stop()
            } catch (ex: Exception) {
                raiseDiagnostic("停止设备 ${nameOf(runtime.device)} 的适配器出错：${safeMessage(ex.message, runtime.secret)}")
            }
        }

        if (job != null) {
            try {
                withTimeout(5_000) { job.join() }
            } catch (_: Exception) {
                // 超时或异常都不影响主流程。
            }
        }

        runtime.machine = null
    }

    private fun onStatusChanged(runtime: DeviceRuntime, status: PrinterStatus?) {
        if (runtime.stopped || status == null) {
            return
        }

        try {
            val events: List<PrinterEvent>
            val transition: StateTransition?
            val ensureRunning: Boolean
            synchronized(runtime.syncRoot) {
                val machine = runtime.machine ?: return
                events = machine.update(status)
                transition = trackTransition(runtime, status)
                ensureRunning = tryMarkEnsureRunning(runtime, status)
            }

            try {
                _statusUpdated.tryEmit(status)
            } catch (ex: Exception) {
                raiseDiagnostic("界面更新状态时出错：${safeMessage(ex.message)}")
            }

            if (transition != null) {
                val pending = transition
                enqueueWrite("状态时间线") { transitionLog.append(pending) }
            }

            if (ensureRunning) {
                // 程序启动或重连后才第一次看到这个任务：补一条"进行中"记录。
                val snapshot = status
                enqueueWrite("任务记录") { ensureRunningRecord(runtime.device.id, snapshot) }
            }

            for (event in events) {
                handleEvent(runtime, event)
            }

            scope.launch { persist(runtime) }
        } catch (ex: Exception) {
            raiseDiagnostic("处理设备 ${nameOf(runtime.device)} 的状态时出错：${safeMessage(ex.message, runtime.secret)}")
        }
    }

    private fun onAdapterError(runtime: DeviceRuntime, message: String?) {
        if (runtime.stopped) {
            return
        }

        raiseDiagnostic("设备 ${nameOf(runtime.device)}：${safeMessage(message, runtime.secret)}")
    }

    private fun handleEvent(runtime: DeviceRuntime, event: PrinterEvent) {
        try {
            _eventRaised.tryEmit(event)
        } catch (ex: Exception) {
            raiseDiagnostic("界面处理事件时出错：${safeMessage(ex.message)}")
        }

        raiseDiagnostic("[${nameOf(runtime.device)}] ${describeEvent(event)}")

        try {
            aggregator.handle(event)
        } catch (ex: Exception) {
            raiseDiagnostic("聚合通知时出错：${safeMessage(ex.message)}")
        }

        enqueueTaskRecord(event)
    }

    // ———————————————————————— 状态时间线与任务记录 ————————————————————————

    private fun trackTransition(runtime: DeviceRuntime, status: PrinterStatus): StateTransition? {
        val at = status.timestamp
        val raw = status.state

        val previous = runtime.lastRawState
        if (previous == null) {
            runtime.lastRawState = raw
            runtime.lastRawStateAt = at
            return StateTransition(
                deviceId = runtime.device.id,
                fromState = JobState.Unknown,
                toState = raw,
                at = at,
                previousStateSeconds = null,
                fileName = status.fileName,
            )
        }

        if (previous == raw) {
            // 状态没变：不追加。
            return null
        }

        val since = runtime.lastRawStateAt ?: at
        runtime.lastRawState = raw
        runtime.lastRawStateAt = at

        var seconds: Double? = null
        val elapsed = Duration.between(since, at).toNanos() / 1_000_000_000.0
        if (elapsed >= 0) {
            seconds = elapsed
        }

        return StateTransition(
            deviceId = runtime.device.id,
            fromState = previous,
            toState = raw,
            at = at,
            previousStateSeconds = seconds,
            fileName = status.fileName,
        )
    }

    private fun enqueueTaskRecord(event: PrinterEvent) {
        val outcome = when (event.kind) {
            PrinterEventKind.Started -> TaskOutcome.Running
            PrinterEventKind.Finished -> TaskOutcome.Finished
            PrinterEventKind.Failed -> TaskOutcome.Failed
            PrinterEventKind.Cancelled -> TaskOutcome.Cancelled
            else -> null
        } ?: return

        val status = event.status
        val taskKey = status?.jobKey
        if (taskKey.isNullOrEmpty()) {
            // 没有任务标识就无法去重，只写状态时间线。
            return
        }

        val deviceId = event.deviceId
        val eventAt = event.timestamp
        val fileName = status.fileName
        val kind = outcome
        val inferred = event.inferred

        enqueueWrite("任务记录") {
            writeTaskRecord(deviceId, taskKey, fileName, eventAt, kind, inferred, status)
        }
    }

    private suspend fun writeTaskRecord(
        deviceId: String,
        taskKey: String,
        fileName: String?,
        eventAt: Instant,
        outcome: TaskOutcome,
        inferred: Boolean,
        status: PrinterStatus?,
    ) {
        if (outcome == TaskOutcome.Running) {
            // 新任务开始：把该设备遗留的"进行中"记录收敛掉。
            closeStaleRunning(deviceId, taskKey, eventAt)
            history.appendOrUpdate(
                TaskRecord(
                    deviceId = deviceId,
                    taskKey = taskKey,
                    fileName = fileName,
                    startedAt = eventAt,
                    endedAt = null,
                    outcome = TaskOutcome.Running,
                    inferred = inferred,
                ),
            )
            return
        }

        // 结束事件：找同 DeviceId + TaskKey 的进行中记录，有就覆盖更新，没有就补一条。
        val existing = history.getRecent(deviceId, HISTORY_LOOKUP_COUNT)
        val running = existing.firstOrNull { it.taskKey == taskKey && it.outcome == TaskOutcome.Running }

        if (running == null) {
            // 结束事件对不上任何"进行中"记录：把该设备遗留下来的旧记录收敛为"未记录结束"。
            closeStaleRunning(deviceId, taskKey, eventAt)
        }

        val record = if (running == null) {
            TaskRecord(
                deviceId = deviceId,
                taskKey = taskKey,
                fileName = fileName,
                startedAt = backComputeStart(eventAt, status?.elapsedSeconds),
                endedAt = eventAt,
                outcome = outcome,
                progressPercent = status?.progressPercent,
                layer = status?.layer,
                totalLayers = status?.totalLayers,
                errorCode = status?.errorCode,
                inferred = true,
            )
        } else {
            TaskRecord(
                deviceId = deviceId,
                taskKey = taskKey,
                fileName = if (fileName.isNullOrEmpty()) running.fileName else fileName,
                startedAt = running.startedAt,
                endedAt = eventAt,
                outcome = outcome,
                progressPercent = status?.progressPercent,
                layer = status?.layer,
                totalLayers = status?.totalLayers,
                errorCode = status?.errorCode,
                inferred = inferred,
            )
        }

        history.appendOrUpdate(record)
    }

    /** 有已打印时长就反推开始时间，否则退回给定时间。 */
    private fun backComputeStart(at: Instant, elapsedSeconds: Int?): Instant =
        if (elapsedSeconds != null && elapsedSeconds > 0) at.minusSeconds(elapsedSeconds.toLong()) else at

    /** 首次观测到某任务处于打印中、且还没为它补过记录时返回 true（同一个任务只返回一次）。 */
    private fun tryMarkEnsureRunning(runtime: DeviceRuntime, status: PrinterStatus): Boolean {
        if (status.state != JobState.Printing && status.state != JobState.Preparing) {
            return false
        }

        val key = status.jobKey
        if (key.isNullOrEmpty() || runtime.lastEnsuredTaskKey == key) {
            return false
        }

        runtime.lastEnsuredTaskKey = key
        return true
    }

    /** 为"程序中途才看到"的任务补一条进行中记录；已有同键记录则跳过补录，但仍会收敛旧记录。 */
    private suspend fun ensureRunningRecord(deviceId: String, status: PrinterStatus) {
        val taskKey = status.jobKey!!

        val at = status.timestamp
        val startAt = backComputeStart(at, status.elapsedSeconds)

        // 无论当前任务是否已有记录，都先收敛该设备遗留的旧"进行中"记录。
        closeStaleRunning(deviceId, taskKey, startAt)

        val existing = history.getRecent(deviceId, HISTORY_LOOKUP_COUNT)
        if (existing.any { it.taskKey == taskKey }) {
            return
        }

        history.appendOrUpdate(
            TaskRecord(
                deviceId = deviceId,
                taskKey = taskKey,
                fileName = status.fileName,
                startedAt = startAt,
                endedAt = null,
                outcome = TaskOutcome.Running,
                inferred = true,
            ),
        )
    }

    /**
     * 同一设备只保留一条"进行中"记录：把除 keepTaskKey 之外的 Running
     * 收敛为 Interrupted（结束时间取新任务开始时间；时钟倒退时钳到 StartedAt）。
     */
    private suspend fun closeStaleRunning(deviceId: String, keepTaskKey: String, endedAt: Instant) {
        val recent = history.getRecent(deviceId, HISTORY_LOOKUP_COUNT)

        for (record in recent) {
            if (record.outcome != TaskOutcome.Running) {
                continue
            }
            if (record.taskKey == keepTaskKey) {
                continue
            }

            val closeAt = if (endedAt < record.startedAt) record.startedAt else endedAt
            history.appendOrUpdate(
                record.copy(
                    outcome = TaskOutcome.Interrupted,
                    endedAt = closeAt,
                ),
            )
        }
    }

    // ———————————————————————— 后台写入链 ————————————————————————

    private fun enqueueWrite(description: String, work: suspend () -> Unit) {
        synchronized(writeLock) {
            val prev = writeTail
            writeTail = writerScope.async {
                prev.await()
                runWrite(description, work)
            }
        }
    }

    private suspend fun runWrite(description: String, work: suspend () -> Unit) {
        try {
            work()
        } catch (ex: Exception) {
            raiseDiagnostic("写入$description 失败：${safeMessage(ex.message)}")
        }
    }

    /** 等待所有已排队的任务记录与状态时间线写入完成（测试与优雅退出用）。 */
    suspend fun flushHistoryWrites() {
        while (true) {
            val pending: Deferred<Unit> = synchronized(writeLock) { writeTail }
            pending.await()
            synchronized(writeLock) {
                if (pending === writeTail) {
                    return
                }
            }
        }
    }

    private suspend fun persist(runtime: DeviceRuntime) {
        try {
            val snapshot: PersistedJobState = synchronized(runtime.syncRoot) {
                val machine = runtime.machine ?: return
                machine.snapshot()
            }
            stateStore.save(snapshot)
        } catch (ex: Exception) {
            raiseDiagnostic("保存设备 ${nameOf(runtime.device)} 的状态失败：${safeMessage(ex.message)}")
        }
    }

    /** 把"连不上/出错"统一转成一条 Offline 状态喂给状态机，让离线通知照常走。 */
    private fun feedOffline(runtime: DeviceRuntime, reason: String) {
        val status = PrinterStatus(
            deviceId = runtime.device.id,
            online = false,
            state = JobState.Offline,
            errorCode = reason,
            timestamp = Instant.now(),
        )
        onStatusChanged(runtime, status)
    }

    // ———————————————————————— 辅助 ————————————————————————

    private fun setDevices(devices: List<Device>) {
        synchronized(devicesLock) {
            devicesList = devices.toList()
        }
    }

    private fun resolveDisplayName(deviceId: String): String {
        synchronized(devicesLock) {
            for (device in devicesList) {
                if (device.id.equals(deviceId, ignoreCase = true)) {
                    return nameOf(device)
                }
            }
        }
        return deviceId
    }

    private fun nameOf(device: Device): String =
        if (device.displayName.isNullOrBlank()) device.id else device.displayName

    private fun raiseDiagnostic(message: String) {
        try {
            _diagnostic.tryEmit(message)
        } catch (_: Exception) {
            // 日志订阅者出错不影响主流程。
        }
    }

    private fun safeMessage(ex: Exception): String = safeMessage(ex.message, null)

    private fun safeMessage(message: String?, secret: String? = null): String {
        var text = if (message.isNullOrBlank()) "未知错误" else message
        if (!secret.isNullOrEmpty()) {
            text = text.replace(secret, "***")
        }
        return text
    }

    private fun describeStatus(status: PrinterStatus): String =
        if (status.online) {
            "在线，状态 ${status.state}" + (status.progressPercent?.let { "，进度 ${formatProgress(it)}%" } ?: "")
        } else {
            "离线"
        }

    private fun formatProgress(p: Double): String =
        String.format(Locale.US, "%.1f", p).removeSuffix(".0")

    private fun describeEvent(event: PrinterEvent): String {
        val inferred = if (event.inferred) "（推断）" else ""
        return when (event.kind) {
            PrinterEventKind.Started -> "任务开始"
            PrinterEventKind.Finished -> "任务完成$inferred"
            PrinterEventKind.Failed -> "任务失败"
            PrinterEventKind.Cancelled -> "任务已取消"
            PrinterEventKind.Paused -> "任务已暂停"
            PrinterEventKind.Resumed -> "任务恢复"
            PrinterEventKind.Offline -> "设备离线"
            PrinterEventKind.Online -> "设备恢复在线"
        }
    }

    private class DeviceRuntime(val device: Device) {
        val syncRoot = Any()
        var adapter: PrinterAdapter? = null
        var machine: JobStateMachine? = null
        var runJob: Job? = null
        var secret: String? = null

        /** 上一次看到的原始 JobState（状态时间线用）；null 表示还没收到过状态。 */
        var lastRawState: JobState? = null

        /** 上一次原始 JobState 变化的时间（取状态自带的时间戳）。 */
        var lastRawStateAt: Instant? = null

        /** 已经补过"进行中"记录的任务标识，避免同一任务重复补录。 */
        var lastEnsuredTaskKey: String? = null

        @Volatile
        var stopped: Boolean = false
    }

    private companion object {
        /** 查"是否存在进行中的记录"时最多回看多少条（与存储的单设备上限一致）。 */
        const val HISTORY_LOOKUP_COUNT = 100
    }
}
