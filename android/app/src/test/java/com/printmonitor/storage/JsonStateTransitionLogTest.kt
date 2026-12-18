package com.printmonitor.storage

import com.printmonitor.model.JobState
import com.printmonitor.model.StateTransition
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
 * 状态变化日志 `transitions.json` 的测试，覆盖 C# `JsonStateTransitionLogTests` 的全部场景，
 * 并补充 C# 风格 JSON 兼容与输出格式校验。
 */
class JsonStateTransitionLogTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newLog() = JsonStateTransitionLog(tempFolder.root)

    private fun transition(
        deviceId: String = DEVICE_A,
        from: JobState = JobState.Printing,
        to: JobState = JobState.Finished,
        seconds: Int = 0,
        previousSeconds: Double? = null,
    ): StateTransition = StorageTestSupport.transitionModel(
        deviceId = deviceId,
        from = from,
        to = to,
        seconds = seconds,
        previousSeconds = previousSeconds,
    )

    /** 直接往文件里塞一批 C# 风格的记录，用来快速测条数上限。 */
    private fun seed(log: JsonStateTransitionLog, items: List<JsonObject>) {
        StorageTestSupport.writeJson(File(log.filePath), JsonArray(items))
    }

    @Test
    fun `没有记录时返回空`() {
        runBlocking {
            assertTrue(newLog().getRecent(DEVICE_A).isEmpty())
        }
    }

    @Test
    fun `追加后能完整读回`() {
        runBlocking {
            val log = newLog()
            val item = StateTransition(
                deviceId = DEVICE_A,
                fromState = JobState.Printing,
                toState = JobState.Finished,
                at = StorageTestSupport.T0,
                previousStateSeconds = 50.5,
                fileName = "cube.gcode",
            )

            log.append(item)

            val loaded = log.getRecent(DEVICE_A).single()
            assertEquals(item, loaded)
            assertEquals(50.5, loaded.previousStateSeconds)
        }
    }

    @Test
    fun `首个状态的持续秒数为null也能往返`() {
        runBlocking {
            val log = newLog()

            log.append(transition(from = JobState.Unknown, to = JobState.Idle, previousSeconds = null))

            val loaded = log.getRecent(DEVICE_A).single()
            assertNull(loaded.previousStateSeconds)
            assertEquals(JobState.Unknown, loaded.fromState)
            assertEquals(JobState.Idle, loaded.toState)
        }
    }

    @Test
    fun `只追加_重复内容也各留一条`() {
        runBlocking {
            val log = newLog()

            log.append(transition(seconds = 0))
            log.append(transition(seconds = 0))

            assertEquals(2, log.getRecent(DEVICE_A).size)
        }
    }

    @Test
    fun `按时间倒序返回`() {
        runBlocking {
            val log = newLog()

            log.append(transition(to = JobState.Idle, seconds = 100))
            log.append(transition(to = JobState.Printing, seconds = 300))
            log.append(transition(to = JobState.Paused, seconds = 200))

            val recent = log.getRecent(DEVICE_A)
            assertEquals(
                listOf(JobState.Printing, JobState.Paused, JobState.Idle),
                recent.map { it.toState },
            )
        }
    }

    @Test
    fun `只返回本设备的记录`() {
        runBlocking {
            val log = newLog()

            log.append(transition(deviceId = DEVICE_A, seconds = 1))
            log.append(transition(deviceId = DEVICE_B, seconds = 2))

            assertEquals(1, log.getRecent(DEVICE_A).size)
            assertEquals(1, log.getRecent(DEVICE_B).size)
        }
    }

    @Test
    fun `maxCount生效`() {
        runBlocking {
            val log = newLog()

            for (i in 0 until 5) {
                log.append(transition(seconds = i * 10))
            }

            assertEquals(2, log.getRecent(DEVICE_A, 2).size)
            assertTrue(log.getRecent(DEVICE_A, 0).isEmpty())
            assertTrue(log.getRecent(DEVICE_A, -1).isEmpty())
        }
    }

    @Test
    fun `单设备超过上限时丢弃最旧的`() {
        runBlocking {
            val log = newLog()
            seed(
                log,
                (0 until JsonStateTransitionLog.MAX_PER_DEVICE).map { i ->
                    StorageTestSupport.transitionJson(deviceId = DEVICE_A, seconds = i)
                },
            )

            log.append(StorageTestSupport.transitionModel(deviceId = DEVICE_A, seconds = 100_000))

            val all = log.getRecent(DEVICE_A, JsonStateTransitionLog.MAX_PER_DEVICE * 2)
            assertEquals(JsonStateTransitionLog.MAX_PER_DEVICE, all.size)
            assertEquals(StorageTestSupport.T0.plusSeconds(100_000), all[0].at)
            assertFalse(all.any { it.at == StorageTestSupport.T0 })
        }
    }

    @Test
    fun `合计超过上限时丢弃最旧的`() {
        runBlocking {
            val log = newLog()
            // 8 台设备各 260 条 = 2080 条 > 2000。
            val seeded = ArrayList<JsonObject>()
            for (d in 0 until 8) {
                for (i in 0 until 260) {
                    seeded.add(
                        StorageTestSupport.transitionJson(
                            deviceId = "AA:BB:CC:DD:EE:%02X".format(d),
                            seconds = i,
                        ),
                    )
                }
            }
            seed(log, seeded)

            log.append(StorageTestSupport.transitionModel(deviceId = "AA:BB:CC:DD:EE:FF", seconds = 1_000_000))

            var total = 0
            for (d in 0 until 8) {
                total += log.getRecent("AA:BB:CC:DD:EE:%02X".format(d), 10_000).size
            }
            total += log.getRecent("AA:BB:CC:DD:EE:FF", 10_000).size

            assertEquals(JsonStateTransitionLog.MAX_TOTAL, total)
            assertEquals(1, log.getRecent("AA:BB:CC:DD:EE:FF", 10_000).size)
        }
    }

    @Test
    fun `文件损坏时备份并当空处理`() {
        runBlocking {
            val log = newLog()
            log.append(transition())
            val file = File(log.filePath)

            file.writeText("<<< 坏掉的 JSON >>>", Charsets.UTF_8)

            assertTrue(log.getRecent(DEVICE_A).isEmpty())
            assertFalse(file.exists())
            assertTrue(File(log.filePath + ".bak").exists())
        }
    }

    @Test
    fun `损坏后可以恢复写入`() {
        runBlocking {
            val log = newLog()
            File(log.filePath).writeText("不是 JSON", Charsets.UTF_8)

            assertTrue(log.getRecent(DEVICE_A).isEmpty())

            log.append(transition())
            assertEquals(1, log.getRecent(DEVICE_A).size)
        }
    }

    @Test
    fun `写入原子_不留临时文件`() {
        runBlocking {
            val log = newLog()

            for (i in 0 until 20) {
                log.append(transition(seconds = i))
            }

            assertEquals(20, log.getRecent(DEVICE_A, 100).size)
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `状态枚举以文本保存_便于人工排查`() {
        runBlocking {
            val log = newLog()

            log.append(transition(to = JobState.Finished))

            val text = File(log.filePath).readText(Charsets.UTF_8)
            assertTrue(text.contains("\"toState\": \"Finished\""))
            assertTrue(text.contains("\"fromState\": \"Printing\""))
        }
    }

    @Test
    fun `主键为空时抛异常`() {
        StorageTestSupport.assertIllegalArgument { newLog().getRecent(" ") }
        StorageTestSupport.assertIllegalArgument { newLog().append(transition(deviceId = " ")) }
    }

    @Test
    fun `并发追加不会破坏文件`() {
        runBlocking {
            val log = newLog()

            List(8) { i ->
                async(Dispatchers.Default) {
                    log.append(transition(deviceId = "AA:BB:CC:DD:EE:%02X".format(i)))
                }
            }.awaitAll()

            for (i in 0 until 8) {
                assertEquals(1, log.getRecent("AA:BB:CC:DD:EE:%02X".format(i)).size)
            }
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `兼容Csharp风格的transitions_json`() {
        runBlocking {
            val log = newLog()
            File(log.filePath).writeText(
                """
                [
                  // C# 端写出的状态变化（时间带 +08:00 偏移、枚举为文本、null 字段照写）
                  {
                    "deviceId": "$DEVICE_A",
                    "fromState": "Printing",
                    "toState": "Finished",
                    "at": "${StorageTestSupport.csharpTime(StorageTestSupport.T0)}",
                    "previousStateSeconds": 50.5,
                    "fileName": "cube.gcode",
                    "unknownFutureField": true
                  },
                ]
                """.trimIndent(),
                Charsets.UTF_8,
            )

            val loaded = log.getRecent(DEVICE_A).single()
            assertEquals(DEVICE_A, loaded.deviceId)
            assertEquals(JobState.Printing, loaded.fromState)
            assertEquals(JobState.Finished, loaded.toState)
            assertEquals(StorageTestSupport.T0, loaded.at)
            assertEquals(50.5, loaded.previousStateSeconds)
            assertEquals("cube.gcode", loaded.fileName)
        }
    }
}
