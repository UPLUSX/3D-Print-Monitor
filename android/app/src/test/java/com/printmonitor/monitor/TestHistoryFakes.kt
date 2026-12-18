// 测试假实现（对应 C# HistoryFakes.cs）。
package com.printmonitor.monitor

import com.printmonitor.model.StateTransition
import com.printmonitor.model.StateTransitionLog
import com.printmonitor.model.TaskHistoryStore
import com.printmonitor.model.TaskRecord

/** 内存版任务记录存储：可统计写入次数，也可配置成写入抛异常。 */
class FakeTaskHistoryStore : TaskHistoryStore {
    private val lock = Any()
    private val recordsInternal = mutableListOf<TaskRecord>()

    @Volatile
    var throwOnWrite: Exception? = null

    var appendCount = 0
        private set

    val records: List<TaskRecord> get() = synchronized(lock) { recordsInternal.toList() }

    override suspend fun getRecent(deviceId: String, maxCount: Int): List<TaskRecord> =
        synchronized(lock) {
            recordsInternal
                .filter { it.deviceId.equals(deviceId, ignoreCase = true) }
                .sortedByDescending { it.startedAt }
                .take(maxCount)
        }

    override suspend fun getAllRecent(maxCount: Int): List<TaskRecord> =
        synchronized(lock) { recordsInternal.sortedByDescending { it.startedAt }.take(maxCount) }

    override suspend fun appendOrUpdate(record: TaskRecord) {
        throwOnWrite?.let { throw it }
        synchronized(lock) {
            val index = recordsInternal.indexOfFirst {
                it.deviceId.equals(record.deviceId, ignoreCase = true) && it.taskKey == record.taskKey
            }
            if (index >= 0) {
                recordsInternal[index] = record
            } else {
                recordsInternal.add(record)
            }
            appendCount++
        }
    }
}

/** 内存版状态变化日志。 */
class FakeStateTransitionLog : StateTransitionLog {
    private val lock = Any()
    private val itemsInternal = mutableListOf<StateTransition>()

    @Volatile
    var throwOnWrite: Exception? = null

    val items: List<StateTransition> get() = synchronized(lock) { itemsInternal.toList() }

    override suspend fun append(transition: StateTransition) {
        throwOnWrite?.let { throw it }
        synchronized(lock) { itemsInternal.add(transition) }
    }

    override suspend fun getRecent(deviceId: String, maxCount: Int): List<StateTransition> =
        synchronized(lock) {
            itemsInternal
                .filter { it.deviceId.equals(deviceId, ignoreCase = true) }
                .sortedByDescending { it.at }
                .take(maxCount)
        }
}
