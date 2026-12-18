package com.printmonitor.storage

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.StateTransition
import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 跨存储的格式约定测试：
 * - 文件名与 C# 版一致（devices.json / state.json / transitions.json / history.json）；
 * - 读：容忍 C# 端允许的注释、尾随逗号、未知字段；
 * - 写：输出是标准 JSON（严格解析器可直接解析），字段 camelCase、枚举文本、时间为 ISO-8601 UTC 瞬时。
 */
class StorageFormatTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `四个JSON存储的文件名与Csharp版一致`() {
        runBlocking {
            val registry = JsonDeviceRegistry(tempFolder.root)
            val stateStore = JsonStateStore(tempFolder.root)
            val log = JsonStateTransitionLog(tempFolder.root)
            val history = JsonTaskHistoryStore(tempFolder.root)

            registry.save(listOf(Device(id = DEVICE_A, brand = Brands.BAMBU)))
            stateStore.save(
                PersistedJobState(
                    deviceId = DEVICE_A,
                    state = JobState.Idle,
                    updatedAt = StorageTestSupport.T0,
                ),
            )
            log.append(
                StateTransition(
                    deviceId = DEVICE_A,
                    toState = JobState.Idle,
                    at = StorageTestSupport.T0,
                ),
            )
            history.appendOrUpdate(
                TaskRecord(
                    deviceId = DEVICE_A,
                    taskKey = "task-1",
                    startedAt = StorageTestSupport.T0,
                ),
            )

            assertEquals("devices.json", File(registry.filePath).name)
            assertEquals("state.json", File(stateStore.filePath).name)
            assertEquals("transitions.json", File(log.filePath).name)
            assertEquals("history.json", File(history.filePath).name)
            for (name in listOf("devices.json", "state.json", "transitions.json", "history.json")) {
                assertTrue("缺少 $name", File(tempFolder.root, name).isFile)
            }
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `所有JSON存储都能读取带注释和尾随逗号的Csharp风格文件`() {
        runBlocking {
            val registry = JsonDeviceRegistry(tempFolder.root)
            val stateStore = JsonStateStore(tempFolder.root)
            val log = JsonStateTransitionLog(tempFolder.root)
            val history = JsonTaskHistoryStore(tempFolder.root)
            val t = StorageTestSupport.csharpTime(StorageTestSupport.T0)

            File(registry.filePath).writeText(
                """
                [
                  // 注释
                  {"id": "$DEVICE_A", "brand": "bambu", "enabled": true,},
                ]
                """.trimIndent(),
                Charsets.UTF_8,
            )
            File(stateStore.filePath).writeText(
                """
                {
                  // 注释
                  "$DEVICE_A": {"deviceId": "$DEVICE_A", "state": "Idle", "updatedAt": "$t",},
                }
                """.trimIndent(),
                Charsets.UTF_8,
            )
            File(log.filePath).writeText(
                """
                [
                  {"deviceId": "$DEVICE_A", "toState": "Idle", "at": "$t",},
                ]
                """.trimIndent(),
                Charsets.UTF_8,
            )
            File(history.filePath).writeText(
                """
                [
                  {"deviceId": "$DEVICE_A", "taskKey": "task-1", "startedAt": "$t",},
                ]
                """.trimIndent(),
                Charsets.UTF_8,
            )

            assertEquals(DEVICE_A, registry.load().single().id)
            assertEquals(JobState.Idle, stateStore.get(DEVICE_A)?.state)
            assertEquals(JobState.Idle, log.getRecent(DEVICE_A).single().toState)
            assertEquals("task-1", history.getRecent(DEVICE_A).single().taskKey)

            // 读取成功，不应产生损坏备份。
            for (name in listOf("devices.json", "state.json", "transitions.json", "history.json")) {
                assertFalse("$name 不应被备份", File(tempFolder.root, name + ".bak").exists())
            }
        }
    }

    @Test
    fun `输出可被标准JSON解析且字段与枚举为Csharp风格`() {
        runBlocking {
            val registry = JsonDeviceRegistry(tempFolder.root)
            val stateStore = JsonStateStore(tempFolder.root)
            val log = JsonStateTransitionLog(tempFolder.root)
            val history = JsonTaskHistoryStore(tempFolder.root)

            registry.save(listOf(Device(id = DEVICE_A, brand = Brands.BAMBU, displayName = "书房打印机")))
            stateStore.save(
                PersistedJobState(
                    deviceId = DEVICE_A,
                    state = JobState.Printing,
                    jobKey = "task-1",
                    fileName = "cube.gcode",
                    updatedAt = StorageTestSupport.T0,
                ),
            )
            log.append(
                StateTransition(
                    deviceId = DEVICE_A,
                    fromState = JobState.Printing,
                    toState = JobState.Finished,
                    at = StorageTestSupport.T0,
                    previousStateSeconds = 50.5,
                    fileName = "cube.gcode",
                ),
            )
            history.appendOrUpdate(
                TaskRecord(
                    deviceId = DEVICE_A,
                    taskKey = "task-1",
                    fileName = "cube.gcode",
                    startedAt = StorageTestSupport.T0,
                    endedAt = StorageTestSupport.T0.plusSeconds(1800),
                    outcome = TaskOutcome.Finished,
                    progressPercent = 100.0,
                    layer = 320,
                    totalLayers = 320,
                    inferred = true,
                ),
            )

            // 默认（严格）Json 配置不允许注释/尾随逗号：能解析成功说明写出的文件是标准 JSON。
            val device = Json.parseToJsonElement(File(registry.filePath).readText(Charsets.UTF_8))
                .jsonArray.single().jsonObject
            assertEquals(DEVICE_A, device.getValue("id").jsonPrimitive.content)
            assertEquals("bambu", device.getValue("brand").jsonPrimitive.content)
            assertEquals("书房打印机", device.getValue("displayName").jsonPrimitive.content)
            assertEquals("true", device.getValue("enabled").jsonPrimitive.content)
            assertEquals(JsonNull, device.getValue("notes"))

            val state = Json.parseToJsonElement(File(stateStore.filePath).readText(Charsets.UTF_8))
                .jsonObject.getValue(DEVICE_A).jsonObject
            assertEquals("Printing", state.getValue("state").jsonPrimitive.content)
            assertEquals("task-1", state.getValue("jobKey").jsonPrimitive.content)
            assertEquals("cube.gcode", state.getValue("fileName").jsonPrimitive.content)
            assertEquals("2026-01-01T04:00:00Z", state.getValue("updatedAt").jsonPrimitive.content)

            val transition = Json.parseToJsonElement(File(log.filePath).readText(Charsets.UTF_8))
                .jsonArray.single().jsonObject
            assertEquals("Printing", transition.getValue("fromState").jsonPrimitive.content)
            assertEquals("Finished", transition.getValue("toState").jsonPrimitive.content)
            assertEquals("50.5", transition.getValue("previousStateSeconds").jsonPrimitive.content)
            assertEquals("cube.gcode", transition.getValue("fileName").jsonPrimitive.content)

            val record = Json.parseToJsonElement(File(history.filePath).readText(Charsets.UTF_8))
                .jsonArray.single().jsonObject
            assertEquals("Finished", record.getValue("outcome").jsonPrimitive.content)
            assertEquals("2026-01-01T04:00:00Z", record.getValue("startedAt").jsonPrimitive.content)
            assertEquals("2026-01-01T04:30:00Z", record.getValue("endedAt").jsonPrimitive.content)
            assertEquals("320", record.getValue("layer").jsonPrimitive.content)
            assertEquals("320", record.getValue("totalLayers").jsonPrimitive.content)
            assertEquals("true", record.getValue("inferred").jsonPrimitive.content)
        }
    }
}
