package com.printmonitor.storage

import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 任务记录存储 `history.json` 的测试，覆盖 C# `JsonTaskHistoryStoreTests` 的全部场景，
 * 并补充 taskKey 大小写敏感、C# 风格 JSON 兼容与输出格式校验。
 */
class JsonTaskHistoryStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore() = JsonTaskHistoryStore(tempFolder.root)

    private fun record(
        deviceId: String = DEVICE_A,
        taskKey: String = "task-1",
        startSeconds: Int = 0,
        outcome: TaskOutcome = TaskOutcome.Running,
    ): TaskRecord = StorageTestSupport.taskRecordModel(
        deviceId = deviceId,
        taskKey = taskKey,
        startSeconds = startSeconds,
        outcome = outcome,
    )

    /** 直接往文件里塞一批 C# 风格的记录，用来快速测条数上限。 */
    private fun seed(store: JsonTaskHistoryStore, items: List<JsonObject>) {
        StorageTestSupport.writeJson(File(store.filePath), JsonArray(items))
    }

    @Test
    fun `没有记录时返回空`() {
        runBlocking {
            val store = newStore()
            assertTrue(store.getRecent(DEVICE_A).isEmpty())
            assertTrue(store.getAllRecent().isEmpty())
        }
    }

    @Test
    fun `写入后能完整读回`() {
        runBlocking {
            val store = newStore()
            val item = TaskRecord(
                deviceId = DEVICE_A,
                taskKey = "task-1",
                fileName = "cube.gcode",
                startedAt = StorageTestSupport.T0,
                endedAt = StorageTestSupport.T0.plusSeconds(1800),
                outcome = TaskOutcome.Finished,
                progressPercent = 100.0,
                layer = 320,
                totalLayers = 320,
                errorCode = null,
                inferred = true,
            )

            store.appendOrUpdate(item)

            val loaded = store.getRecent(DEVICE_A).single()
            assertEquals(item, loaded)
            assertEquals(100.0, loaded.progressPercent)
            assertEquals(320, loaded.layer)
            assertEquals(320, loaded.totalLayers)
            assertTrue(loaded.inferred)
            assertNull(loaded.errorCode)
        }
    }

    @Test
    fun `同设备同任务覆盖更新`() {
        runBlocking {
            val store = newStore()

            store.appendOrUpdate(record(startSeconds = 0))
            store.appendOrUpdate(
                record(startSeconds = 0).copy(
                    endedAt = StorageTestSupport.T0.plusSeconds(600),
                    outcome = TaskOutcome.Finished,
                    progressPercent = 100.0,
                ),
            )

            val loaded = store.getRecent(DEVICE_A).single()
            assertEquals(TaskOutcome.Finished, loaded.outcome)
            assertEquals(StorageTestSupport.T0, loaded.startedAt)
            assertEquals(StorageTestSupport.T0.plusSeconds(600), loaded.endedAt)
        }
    }

    @Test
    fun `不同任务互不覆盖`() {
        runBlocking {
            val store = newStore()

            store.appendOrUpdate(record(taskKey = "task-1"))
            store.appendOrUpdate(record(taskKey = "task-2"))

            assertEquals(2, store.getRecent(DEVICE_A).size)
        }
    }

    @Test
    fun `设备主键大小写不同视为同一台`() {
        runBlocking {
            val store = newStore()

            store.appendOrUpdate(record(deviceId = "aa:bb:cc:dd:ee:01"))
            store.appendOrUpdate(record(deviceId = DEVICE_A).copy(outcome = TaskOutcome.Finished))

            val loaded = store.getRecent(DEVICE_A).single()
            assertEquals(TaskOutcome.Finished, loaded.outcome)
        }
    }

    @Test
    fun `任务标识大小写敏感`() {
        runBlocking {
            val store = newStore()

            // C# `IsSameTask` 对 TaskKey 用 Ordinal 比较：大小写不同是两个任务。
            store.appendOrUpdate(record(taskKey = "task-1"))
            store.appendOrUpdate(record(taskKey = "TASK-1"))

            assertEquals(2, store.getRecent(DEVICE_A).size)
        }
    }

    @Test
    fun `按开始时间倒序返回`() {
        runBlocking {
            val store = newStore()

            store.appendOrUpdate(record(taskKey = "t1", startSeconds = 100))
            store.appendOrUpdate(record(taskKey = "t2", startSeconds = 300))
            store.appendOrUpdate(record(taskKey = "t3", startSeconds = 200))

            val recent = store.getRecent(DEVICE_A)
            assertEquals(listOf("t2", "t3", "t1"), recent.map { it.taskKey })
        }
    }

    @Test
    fun `全部设备按开始时间倒序返回`() {
        runBlocking {
            val store = newStore()

            store.appendOrUpdate(record(deviceId = DEVICE_A, taskKey = "a1", startSeconds = 100))
            store.appendOrUpdate(record(deviceId = DEVICE_B, taskKey = "b1", startSeconds = 300))
            store.appendOrUpdate(record(deviceId = DEVICE_A, taskKey = "a2", startSeconds = 200))

            val all = store.getAllRecent()
            assertEquals(listOf("b1", "a2", "a1"), all.map { it.taskKey })
        }
    }

    @Test
    fun `maxCount生效`() {
        runBlocking {
            val store = newStore()

            for (i in 0 until 5) {
                store.appendOrUpdate(record(taskKey = "t$i", startSeconds = i * 10))
            }

            assertEquals(2, store.getRecent(DEVICE_A, 2).size)
            assertEquals(3, store.getAllRecent(3).size)
            assertTrue(store.getRecent(DEVICE_A, 0).isEmpty())
            assertTrue(store.getAllRecent(-1).isEmpty())
        }
    }

    @Test
    fun `单设备超过上限时丢弃最旧的`() {
        runBlocking {
            val store = newStore()
            seed(
                store,
                (0 until JsonTaskHistoryStore.MAX_PER_DEVICE).map { i ->
                    StorageTestSupport.taskRecordJson(deviceId = DEVICE_A, taskKey = "t$i", startSeconds = i)
                },
            )

            store.appendOrUpdate(record(taskKey = "newest", startSeconds = 10_000))

            val all = store.getRecent(DEVICE_A, JsonTaskHistoryStore.MAX_PER_DEVICE * 2)
            assertEquals(JsonTaskHistoryStore.MAX_PER_DEVICE, all.size)
            assertEquals("newest", all[0].taskKey)
            assertFalse(all.any { it.taskKey == "t0" })
            assertTrue(all.any { it.taskKey == "t1" })
        }
    }

    @Test
    fun `合计超过上限时丢弃最旧的`() {
        runBlocking {
            val store = newStore()
            // 6 台设备各 100 条 = 600 条 > 500。
            val seeded = ArrayList<JsonObject>()
            for (d in 0 until 6) {
                for (i in 0 until JsonTaskHistoryStore.MAX_PER_DEVICE) {
                    seeded.add(
                        StorageTestSupport.taskRecordJson(
                            deviceId = "AA:BB:CC:DD:EE:%02X".format(d),
                            taskKey = "t$i",
                            startSeconds = i,
                        ),
                    )
                }
            }
            seed(store, seeded)

            store.appendOrUpdate(record(deviceId = "AA:BB:CC:DD:EE:FF", taskKey = "newest", startSeconds = 100_000))

            val all = store.getAllRecent(10_000)
            assertEquals(JsonTaskHistoryStore.MAX_TOTAL, all.size)
            assertEquals("newest", all[0].taskKey)
        }
    }

    @Test
    fun `文件损坏时备份并当空处理`() {
        runBlocking {
            val store = newStore()
            store.appendOrUpdate(record())
            val file = File(store.filePath)

            file.writeText("<<< 坏掉的 JSON >>>", Charsets.UTF_8)

            assertTrue(store.getRecent(DEVICE_A).isEmpty())
            assertFalse(file.exists())
            assertTrue(File(store.filePath + ".bak").exists())
        }
    }

    @Test
    fun `损坏后可以恢复写入`() {
        runBlocking {
            val store = newStore()
            File(store.filePath).writeText("不是 JSON", Charsets.UTF_8)

            assertTrue(store.getAllRecent().isEmpty())

            store.appendOrUpdate(record())
            assertEquals(1, store.getRecent(DEVICE_A).size)
        }
    }

    @Test
    fun `写入原子_不留临时文件`() {
        runBlocking {
            val store = newStore()

            for (i in 0 until 20) {
                store.appendOrUpdate(record(taskKey = "task-$i", startSeconds = i))
            }

            assertEquals("task-19", store.getRecent(DEVICE_A)[0].taskKey)
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `结局枚举以文本保存_便于人工排查`() {
        runBlocking {
            val store = newStore()

            store.appendOrUpdate(record(outcome = TaskOutcome.Cancelled))

            val text = File(store.filePath).readText(Charsets.UTF_8)
            assertTrue(text.contains("\"outcome\": \"Cancelled\""))
        }
    }

    @Test
    fun `主键或任务标识为空时抛异常`() {
        StorageTestSupport.assertIllegalArgument { newStore().getRecent(" ") }
        StorageTestSupport.assertIllegalArgument { newStore().appendOrUpdate(record(deviceId = " ")) }
        StorageTestSupport.assertIllegalArgument { newStore().appendOrUpdate(record(taskKey = " ")) }
    }

    @Test
    fun `并发写入不会破坏文件`() {
        runBlocking {
            val store = newStore()

            List(8) { i ->
                async(Dispatchers.Default) {
                    store.appendOrUpdate(record(deviceId = "AA:BB:CC:DD:EE:%02X".format(i), taskKey = "t1"))
                }
            }.awaitAll()

            for (i in 0 until 8) {
                assertEquals(1, store.getRecent("AA:BB:CC:DD:EE:%02X".format(i)).size)
            }
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `兼容Csharp风格的history_json`() {
        runBlocking {
            val store = newStore()
            File(store.filePath).writeText(
                """
                [
                  // C# 端写出的任务记录（时间带 +08:00 偏移、结局为文本、null 字段照写）
                  {
                    "deviceId": "$DEVICE_A",
                    "taskKey": "task-1",
                    "fileName": "cube.gcode",
                    "startedAt": "${StorageTestSupport.csharpTime(StorageTestSupport.T0)}",
                    "endedAt": "${StorageTestSupport.csharpTime(StorageTestSupport.T0.plusSeconds(1800))}",
                    "outcome": "Finished",
                    "progressPercent": 100.0,
                    "layer": 320,
                    "totalLayers": 320,
                    "errorCode": null,
                    "inferred": true,
                    "unknownFutureField": 1
                  },
                  {
                    "deviceId": "$DEVICE_B",
                    "taskKey": "task-2",
                    "startedAt": "${StorageTestSupport.csharpTime(StorageTestSupport.T0.plusSeconds(3600))}"
                  },
                ]
                """.trimIndent(),
                Charsets.UTF_8,
            )

            val first = store.getRecent(DEVICE_A).single()
            assertEquals("task-1", first.taskKey)
            assertEquals("cube.gcode", first.fileName)
            assertEquals(StorageTestSupport.T0, first.startedAt)
            assertEquals(StorageTestSupport.T0.plusSeconds(1800), first.endedAt)
            assertEquals(TaskOutcome.Finished, first.outcome)
            assertEquals(100.0, first.progressPercent)
            assertEquals(320, first.layer)
            assertEquals(320, first.totalLayers)
            assertNull(first.errorCode)
            assertTrue(first.inferred)

            // 省略的可选字段按 C# 默认值补齐：outcome 默认 Running，inferred 默认 false。
            val second = store.getRecent(DEVICE_B).single()
            assertEquals("task-2", second.taskKey)
            assertEquals(StorageTestSupport.T0.plusSeconds(3600), second.startedAt)
            assertEquals(TaskOutcome.Running, second.outcome)
            assertNull(second.endedAt)
            assertNull(second.fileName)
            assertFalse(second.inferred)
        }
    }

    @Test
    fun `输出字段与时间为Csharp风格`() {
        runBlocking {
            val store = newStore()
            store.appendOrUpdate(record(outcome = TaskOutcome.Cancelled))

            val text = File(store.filePath).readText(Charsets.UTF_8)
            assertTrue(text.contains("\"deviceId\": \"$DEVICE_A\""))
            assertTrue(text.contains("\"taskKey\": \"task-1\""))
            assertTrue(text.contains("\"outcome\": \"Cancelled\""))
            assertTrue(text.contains("\"startedAt\": \"${StorageTestSupport.T0}\""))
            assertTrue(text.contains("\"endedAt\": null"))
            assertTrue(text.contains("\"inferred\": false"))
        }
    }
}
