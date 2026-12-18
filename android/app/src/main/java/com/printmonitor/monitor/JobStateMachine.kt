// 从 C# src/PrintMonitor.Monitoring/JobStateMachine.cs 逐行移植。
// 单台设备的任务状态机：把适配器上报的 PrinterStatus 序列转成 PrinterEvent。
package com.printmonitor.monitor

import com.printmonitor.model.JobState
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
import java.time.Duration
import java.time.Instant

/**
 * 规则（与 C# 一致）：
 * 1. 只有状态发生变化才产出事件，重复状态不产出。
 * 2. 进入 Printing/Preparing → Started；Printing/Preparing/Paused → Finished 产出 Finished；
 *    → Failed 产出 Failed；→ Cancelled 产出 Cancelled；→ Paused 产出 Paused；
 *    从 Paused 回到 Printing（或 Preparing）产出 Resumed；
 *    Online=false 或 State=Offline 产出 Offline；从 Offline 恢复产出 Online。
 * 3. 只有"前一个状态"属于 {Printing, Preparing, Paused} 时才允许产出 Finished / Failed / Cancelled，
 *    从 Idle/Unknown 直接跳到 Finished 不产出（防误报）。
 * 4. 去抖：Finished 需要连续两次确认且两次间隔 ≥ 1 秒才产出；Failed / Cancelled 立即产出。
 * 5. 漏报兜底：构造时 persisted 为 Printing/Preparing/Paused，而第一条状态是 Finished；
 *    或第一条状态是 Idle 且 JobKey 与 persisted 的 JobKey 不同 → 产出 Finished（Inferred=true）。
 * 6. 重启不补发：persisted 已是 Finished 且 JobKey 相同，第一条 Finished 不产出事件。
 * 7. 状态变化被确认后 Snapshot 反映最新状态（去抖等待期间仍保持旧状态）。
 * 补充 A：首帧就是 Offline 时也产出一次 Offline 事件。
 * 补充 B（规则 3 的显式扩展）：断线前 ∈ {Printing, Preparing, Paused}，恢复连接时已是
 * Finished / Failed / Cancelled → 补报对应事件（Inferred=true）；
 * 恢复时是 Idle 且任务标识与断线前不同 → 补报 Finished（Inferred=true）；
 * 断线前不是进行中、或恢复时是 Idle 且任务标识没变 → 不补报。
 *
 * 线程安全：update 与 snapshot 需由调用方串行调用（MonitorServiceImpl 已用 per-device 锁）。
 */
class JobStateMachine(
    deviceId: String,
    private val persisted: PersistedJobState?,
    finishDebounce: Duration = DEFAULT_FINISH_DEBOUNCE,
) {
    init {
        require(deviceId.isNotBlank()) { "设备主键不能为空。" }
    }

    private val deviceId: String = deviceId

    /** Finished 去抖所需的最小确认间隔。 */
    private val finishDebounce: Duration = if (finishDebounce.isNegative) Duration.ZERO else finishDebounce

    private var initialized = false
    private var state: JobState = persisted?.state ?: JobState.Unknown
    private var jobKey: String? = persisted?.jobKey
    private var fileName: String? = persisted?.fileName
    private var updatedAt: Instant = persisted?.updatedAt ?: Instant.now()

    // Finished 去抖：首次看到 Finished 时只记时间戳，不产出事件。
    private var finishPending = false
    private var finishFirstSeen: Instant = Instant.EPOCH
    private var finishFromState: JobState = JobState.Unknown

    // 断线前的最后已知状态与任务标识：用于恢复连接后补报"断线期间结束的任务"。
    private var offlineFromActive = false
    private var offlineFromState: JobState = JobState.Unknown
    private var offlineJobKey: String? = null

    /** 当前已确认的状态。 */
    val currentState: JobState get() = state

    /** 当前任务标识。 */
    val currentJobKey: String? get() = jobKey

    /** Finished 是否正处于去抖等待中（尚未确认）。 */
    val isFinishPending: Boolean get() = finishPending

    /** 当前状态快照，供外部持久化。 */
    fun snapshot(): PersistedJobState = PersistedJobState(
        deviceId = deviceId,
        state = state,
        jobKey = jobKey,
        fileName = fileName,
        updatedAt = updatedAt,
    )

    /** 喂入一条状态，返回本次产出的事件（可能为空）。 */
    fun update(status: PrinterStatus): List<PrinterEvent> {
        val events = mutableListOf<PrinterEvent>()
        val effective = effective(status)
        val timestamp = status.timestamp

        if (!initialized) {
            initialized = true
            handleFirstStatus(status, effective, timestamp, events)
            return events
        }

        val prev = state

        // —— Finished 去抖 ——
        if (effective == JobState.Finished && isActive(prev)) {
            if (!finishPending) {
                // 第一次确认：只记录，不产出事件。
                finishPending = true
                finishFirstSeen = timestamp
                finishFromState = prev
                return events
            }

            if (Duration.between(finishFirstSeen, timestamp) < finishDebounce) {
                // 间隔不够，继续等。
                return events
            }

            finishPending = false
            applyState(JobState.Finished, status, timestamp)
            events.add(
                newEvent(
                    PrinterEventKind.Finished,
                    finishFromState,
                    JobState.Finished,
                    status,
                    timestamp,
                    inferred = false,
                    reason = "连续两次确认任务已完成（去抖通过）。",
                ),
            )
            return events
        }

        // 任何其他状态都会取消尚未确认的 Finished 去抖。
        finishPending = false

        if (effective == prev) {
            // 重复状态不产出事件。
            return events
        }

        // 断线前的最后已知状态只在这一拍有效，用完即清。
        var offlineFromActiveLocal = false
        var offlineFromStateLocal = JobState.Unknown
        var offlineJobKeyLocal: String? = null

        if (effective == JobState.Offline) {
            // 进入离线：记下断线前的状态与任务标识。
            offlineFromActive = isActive(prev)
            offlineFromState = prev
            offlineJobKey = jobKey
        } else if (prev == JobState.Offline) {
            offlineFromActiveLocal = offlineFromActive
            offlineFromStateLocal = offlineFromState
            offlineJobKeyLocal = offlineJobKey
            offlineFromActive = false
            offlineFromState = JobState.Unknown
            offlineJobKey = null
        }

        applyState(effective, status, timestamp)

        if (prev == JobState.Offline && effective != JobState.Offline) {
            events.add(
                newEvent(
                    PrinterEventKind.Online,
                    prev,
                    effective,
                    status,
                    timestamp,
                    inferred = false,
                    reason = "设备恢复连接。",
                ),
            )

            // 规则 3 的扩展：断线期间结束的任务要补报。
            addAfterOfflineEvents(offlineFromActiveLocal, offlineFromStateLocal, offlineJobKeyLocal, effective, status, timestamp, events)
        }

        when (effective) {
            JobState.Printing, JobState.Preparing -> {
                if (prev == JobState.Paused) {
                    events.add(
                        newEvent(
                            PrinterEventKind.Resumed,
                            prev,
                            effective,
                            status,
                            timestamp,
                            inferred = false,
                            reason = "任务从暂停恢复。",
                        ),
                    )
                } else if (!isActive(prev) && !isSameJobAfterOffline(prev, offlineFromActiveLocal, offlineJobKeyLocal, status)) {
                    events.add(
                        newEvent(
                            PrinterEventKind.Started,
                            prev,
                            effective,
                            status,
                            timestamp,
                            inferred = false,
                            reason = "任务开始。",
                        ),
                    )
                }
            }

            JobState.Paused -> {
                events.add(
                    newEvent(
                        PrinterEventKind.Paused,
                        prev,
                        effective,
                        status,
                        timestamp,
                        inferred = false,
                        reason = "任务已暂停。",
                    ),
                )
            }

            JobState.Finished -> {
                // 前一个状态不是打印中：按规则 3 不产出事件，只更新状态。
            }

            JobState.Failed -> {
                if (isActive(prev)) {
                    events.add(
                        newEvent(
                            PrinterEventKind.Failed,
                            prev,
                            effective,
                            status,
                            timestamp,
                            inferred = false,
                            reason = status.errorCode?.let { "任务失败（错误码 $it）。" } ?: "任务失败。",
                        ),
                    )
                }
            }

            JobState.Cancelled -> {
                if (isActive(prev)) {
                    events.add(
                        newEvent(
                            PrinterEventKind.Cancelled,
                            prev,
                            effective,
                            status,
                            timestamp,
                            inferred = false,
                            reason = "任务被取消。",
                        ),
                    )
                }
            }

            JobState.Unknown, JobState.Idle -> Unit

            JobState.Offline -> {
                events.add(
                    newEvent(
                        PrinterEventKind.Offline,
                        prev,
                        effective,
                        status,
                        timestamp,
                        inferred = false,
                        reason = status.errorCode?.let { "设备离线（$it）。" } ?: "设备离线。",
                    ),
                )
            }
        }

        return events
    }

    private fun handleFirstStatus(
        status: PrinterStatus,
        effective: JobState,
        timestamp: Instant,
        events: MutableList<PrinterEvent>,
    ) {
        val previous = persisted?.state ?: JobState.Unknown

        if (effective == JobState.Offline) {
            // 首帧就离线：断线前的最后已知状态取持久化状态。
            offlineFromActive = isActive(previous)
            offlineFromState = previous
            offlineJobKey = persisted?.jobKey ?: jobKey
        }

        applyState(effective, status, timestamp)

        // 首帧就是离线：从"没有状态"变成"连不上"，必须报一次。
        if (effective == JobState.Offline) {
            events.add(
                newEvent(
                    PrinterEventKind.Offline,
                    previous,
                    JobState.Offline,
                    status,
                    timestamp,
                    inferred = false,
                    reason = status.errorCode?.let { "首帧即为离线（$it）。" } ?: "首帧即为离线。",
                ),
            )
            return
        }

        // 规则 6：persisted 已是 Finished 且 JobKey 相同 → 首帧 Finished 不补发。
        // 规则 5：漏报兜底。
        if (persisted != null && isActive(previous)) {
            if (effective == JobState.Finished) {
                events.add(
                    newEvent(
                        PrinterEventKind.Finished,
                        previous,
                        JobState.Finished,
                        status,
                        timestamp,
                        inferred = true,
                        reason = "上次持久化状态为打印中，重启后首帧即为已完成，推断任务已完成（漏报兜底）。",
                    ),
                )
                return
            }

            if (effective == JobState.Idle && !sameJob(persisted.jobKey, status.jobKey)) {
                events.add(
                    newEvent(
                        PrinterEventKind.Finished,
                        previous,
                        JobState.Idle,
                        status,
                        timestamp,
                        inferred = true,
                        reason = "上次持久化状态为打印中，重启后首帧为空闲且任务标识已变化，推断任务已完成（漏报兜底）。",
                    ),
                )
            }
        }
    }

    private fun applyState(state: JobState, status: PrinterStatus, timestamp: Instant) {
        this.state = state
        if (!status.jobKey.isNullOrEmpty()) {
            jobKey = status.jobKey
        }
        if (!status.fileName.isNullOrEmpty()) {
            fileName = status.fileName
        }
        updatedAt = timestamp
    }

    private fun isSameJobAfterOffline(
        prev: JobState,
        offlineFromActive: Boolean,
        offlineJobKey: String?,
        status: PrinterStatus,
    ): Boolean =
        // 断线前就在打印、恢复后还是同一个任务：不重复报 Started。
        prev == JobState.Offline && offlineFromActive && sameJob(offlineJobKey, status.jobKey)

    /**
     * 断线期间结束的任务补报（规则 3 的显式扩展）。
     */
    private fun addAfterOfflineEvents(
        offlineFromActive: Boolean,
        offlineFromState: JobState,
        offlineJobKey: String?,
        effective: JobState,
        status: PrinterStatus,
        timestamp: Instant,
        events: MutableList<PrinterEvent>,
    ) {
        if (!offlineFromActive) {
            return
        }

        when (effective) {
            JobState.Finished -> {
                events.add(
                    newEvent(
                        PrinterEventKind.Finished,
                        offlineFromState,
                        JobState.Finished,
                        status,
                        timestamp,
                        inferred = true,
                        reason = "断线期间完成：断线前任务仍在进行，恢复连接时已结束。",
                    ),
                )
            }

            JobState.Failed -> {
                events.add(
                    newEvent(
                        PrinterEventKind.Failed,
                        offlineFromState,
                        JobState.Failed,
                        status,
                        timestamp,
                        inferred = true,
                        reason = status.errorCode?.let {
                            "断线期间失败：断线前任务仍在进行，恢复连接时已失败（错误码 $it）。"
                        } ?: "断线期间失败：断线前任务仍在进行，恢复连接时已失败。",
                    ),
                )
            }

            JobState.Cancelled -> {
                events.add(
                    newEvent(
                        PrinterEventKind.Cancelled,
                        offlineFromState,
                        JobState.Cancelled,
                        status,
                        timestamp,
                        inferred = true,
                        reason = "断线期间取消：断线前任务仍在进行，恢复连接时已被取消。",
                    ),
                )
            }

            JobState.Idle -> {
                if (!sameJob(offlineJobKey, status.jobKey)) {
                    events.add(
                        newEvent(
                            PrinterEventKind.Finished,
                            offlineFromState,
                            JobState.Idle,
                            status,
                            timestamp,
                            inferred = true,
                            reason = "断线期间结束：断线前任务仍在进行，恢复连接时已空闲且任务标识已变化。",
                        ),
                    )
                }
            }

            else -> Unit
        }
    }

    private fun newEvent(
        kind: PrinterEventKind,
        from: JobState,
        to: JobState,
        status: PrinterStatus,
        timestamp: Instant,
        inferred: Boolean,
        reason: String,
    ): PrinterEvent = PrinterEvent(
        deviceId = deviceId,
        kind = kind,
        fromState = from,
        toState = to,
        status = status,
        timestamp = timestamp,
        inferred = inferred,
        reason = reason,
    )

    private fun effective(status: PrinterStatus): JobState =
        if (!status.online || status.state == JobState.Offline) JobState.Offline else status.state

    private fun sameJob(a: String?, b: String?): Boolean = a == b

    companion object {
        /** Finished 去抖所需的最小确认间隔。 */
        val DEFAULT_FINISH_DEBOUNCE: Duration = Duration.ofSeconds(1)

        /** 是否属于"任务进行中"的状态（只有这类状态才允许产出 Finished/Failed/Cancelled）。 */
        fun isActive(state: JobState): Boolean =
            state == JobState.Printing || state == JobState.Preparing || state == JobState.Paused
    }
}
