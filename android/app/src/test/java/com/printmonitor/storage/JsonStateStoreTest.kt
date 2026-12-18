package com.printmonitor.storage

import com.printmonitor.model.JobState
import com.printmonitor.model.PersistedJobState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * `state.json` 的测试，覆盖 C# `JsonStateStoreTests` 的全部场景，
 * 并补充大小写不敏感主键、C# 风格 JSON 兼容、输出格式校验。
 */
class JsonStateStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore() = JsonStateStore(tempFolder.root)

    private fun sample(deviceId: String = DEVICE_A) = PersistedJobState(
        deviceId = deviceId,
        state = JobState.Printing,
        jobKey = "task-1",
        fileName = "cube.gcode",
        updatedAt = StorageTestSupport.T0,
    )

    @Test
    fun `没有记录时返回null`() {
        runBlocking {
            val store = newStore()
            assertNull(store.get(DEVICE_A))
        }
    }

    @Test
    fun `保存后能读回`() {
        runBlocking {
            val store = newStore()
            val state = sample()

            store.save(state)
            val loaded = store.get(state.deviceId)

            assertNotNull(loaded)
            assertEquals(state, loaded)
        }
    }

    @Test
    fun `多台设备互不覆盖`() {
        runBlocking {
            val store = newStore()

            store.save(sample(DEVICE_A).copy(state = JobState.Printing))
            store.save(sample(DEVICE_B).copy(state = JobState.Finished))

            assertEquals(JobState.Printing, store.get(DEVICE_A)?.state)
            assertEquals(JobState.Finished, store.get(DEVICE_B)?.state)
        }
    }

    @Test
    fun `同一台设备重复保存以最后一次为准`() {
        runBlocking {
            val store = newStore()

            store.save(sample().copy(state = JobState.Printing))
            store.save(sample().copy(state = JobState.Finished, jobKey = "task-2"))

            val loaded = store.get(DEVICE_A)
            assertNotNull(loaded)
            assertEquals(JobState.Finished, loaded?.state)
            assertEquals("task-2", loaded?.jobKey)
        }
    }

    @Test
    fun `写入原子_不留临时文件`() {
        runBlocking {
            val store = newStore()

            for (i in 0 until 20) {
                store.save(sample().copy(jobKey = "task-$i"))
            }

            assertEquals("task-19", store.get(DEVICE_A)?.jobKey)
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `文件损坏时备份并返回null`() {
        runBlocking {
            val store = newStore()
            store.save(sample())
            val file = File(store.filePath)

            file.writeText("<<< 坏掉的 JSON >>>", Charsets.UTF_8)

            assertNull(store.get(DEVICE_A))
            assertFalse(file.exists())
            assertTrue(File(store.filePath + ".bak").exists())
        }
    }

    @Test
    fun `损坏后可以恢复写入`() {
        runBlocking {
            val store = newStore()
            File(store.filePath).writeText("不是 JSON", Charsets.UTF_8)

            assertNull(store.get(DEVICE_A))

            store.save(sample())
            assertEquals(JobState.Printing, store.get(DEVICE_A)?.state)
        }
    }

    @Test
    fun `状态枚举以文本保存_便于人工排查`() {
        runBlocking {
            val store = newStore()

            store.save(sample().copy(state = JobState.Finished))

            val text = File(store.filePath).readText(Charsets.UTF_8)
            assertTrue(text.contains("Finished"))
        }
    }

    @Test
    fun `主键为空时抛异常`() {
        StorageTestSupport.assertIllegalArgument { newStore().get(" ") }
        StorageTestSupport.assertIllegalArgument {
            newStore().save(PersistedJobState(deviceId = " ", state = JobState.Idle))
        }
    }

    @Test
    fun `并发保存不会破坏文件`() {
        runBlocking {
            val store = newStore()

            List(8) { i ->
                async(Dispatchers.Default) {
                    store.save(sample("AA:BB:CC:DD:EE:%02X".format(i)))
                }
            }.awaitAll()

            for (i in 0 until 8) {
                assertNotNull(store.get("AA:BB:CC:DD:EE:%02X".format(i)))
            }
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `设备主键大小写不敏感`() {
        runBlocking {
            val store = newStore()

            store.save(sample(DEVICE_A))
            assertEquals(JobState.Printing, store.get(DEVICE_A.lowercase())?.state)

            // 大小写不同视为同一台设备：覆盖而不是新增。
            store.save(sample(DEVICE_A.lowercase()).copy(state = JobState.Finished))
            val map = Json.parseToJsonElement(File(store.filePath).readText(Charsets.UTF_8)).jsonObject
            assertEquals(1, map.size)
            assertEquals(JobState.Finished, store.get(DEVICE_A)?.state)
        }
    }

    @Test
    fun `兼容Csharp风格的state_json`() {
        runBlocking {
            val store = newStore()
            val seed = buildJsonObject {
                put(
                    DEVICE_A,
                    buildJsonObject {
                        put("deviceId", DEVICE_A)
                        put("state", "Printing")
                        put("jobKey", "task-1")
                        put("fileName", "cube.gcode")
                        // C# DateTimeOffset 默认带 +08:00 偏移
                        put("updatedAt", StorageTestSupport.csharpTime(StorageTestSupport.T0))
                        put("unknownFutureField", 42)
                    },
                )
                put(
                    DEVICE_B,
                    buildJsonObject {
                        put("deviceId", DEVICE_B)
                        // 缺 updatedAt：C# 默认取当前时间
                        put("state", "Finished")
                    },
                )
            }
            StorageTestSupport.writeJson(File(store.filePath), seed)

            val before = Instant.now()
            val a = store.get(DEVICE_A)
            val b = store.get(DEVICE_B)
            val after = Instant.now()

            assertNotNull(a)
            assertEquals(JobState.Printing, a?.state)
            assertEquals("task-1", a?.jobKey)
            assertEquals("cube.gcode", a?.fileName)
            assertEquals(StorageTestSupport.T0, a?.updatedAt)

            assertNotNull(b)
            val bState = b!!
            assertEquals(JobState.Finished, bState.state)
            assertNull(bState.jobKey)
            // 缺失 updatedAt 时按"当前时间"补齐，而不是抛错。
            assertFalse(bState.updatedAt.isBefore(before))
            assertFalse(bState.updatedAt.isAfter(after))
        }
    }

    @Test
    fun `输出键为设备主键且时间为UTC瞬时`() {
        runBlocking {
            val store = newStore()
            store.save(sample())

            val text = File(store.filePath).readText(Charsets.UTF_8)

            // JSON 对象键就是设备主键；state 为枚举文本；时间写成 ISO-8601 UTC 瞬时。
            assertTrue(text.contains("\"$DEVICE_A\": {"))
            assertTrue(text.contains("\"state\": \"Printing\""))
            assertTrue(text.contains("\"updatedAt\": \"${StorageTestSupport.T0}\""))
            // Instant.toString() 的 UTC 形式，C# DateTimeOffset 可直接解析。
            assertEquals("2026-01-01T04:00:00Z", StorageTestSupport.T0.toString())
        }
    }
}
