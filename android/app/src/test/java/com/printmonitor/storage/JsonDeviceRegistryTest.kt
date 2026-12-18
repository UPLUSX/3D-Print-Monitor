package com.printmonitor.storage

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * `devices.json` 的测试，覆盖 C# `JsonDeviceRegistryTests` 的全部场景，
 * 并补充 C# 风格 JSON 兼容性、字段名与 null 保留、文件名校验。
 */
class JsonDeviceRegistryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newRegistry() = JsonDeviceRegistry(tempFolder.root)

    private fun sampleDevice(id: String = "AA:BB:CC:DD:EE:FF") = Device(
        id = id,
        brand = Brands.BAMBU,
        model = "X1C",
        serial = "SN-001",
        hostname = "x1c.local",
        displayName = "书房打印机",
        host = "192.168.1.50",
        port = 8883,
        enabled = true,
        notes = "测试设备",
    )

    @Test
    fun `目录不存在时返回空列表`() {
        runBlocking {
            val dir = File(tempFolder.root, "does-not-exist")
            val devices = JsonDeviceRegistry(dir).load()
            assertTrue(devices.isEmpty())
        }
    }

    @Test
    fun `保存时自动创建数据目录_文件名为devices_json`() {
        runBlocking {
            val dir = File(tempFolder.root, "nested/data")
            val registry = JsonDeviceRegistry(dir)
            registry.save(listOf(sampleDevice()))

            val file = File(registry.filePath)
            assertTrue(file.isFile)
            assertEquals("devices.json", file.name)
            assertEquals(File(dir, "devices.json").absolutePath, file.absolutePath)
        }
    }

    @Test
    fun `保存后能原样读回`() {
        runBlocking {
            val registry = newRegistry()
            val device = sampleDevice()

            registry.save(listOf(device))
            val devices = registry.load()

            assertEquals(1, devices.size)
            assertEquals(device, devices.single())
        }
    }

    @Test
    fun `多台设备往返`() {
        runBlocking {
            val registry = newRegistry()
            registry.save(
                listOf(
                    sampleDevice("AA:BB:CC:DD:EE:01"),
                    sampleDevice("AA:BB:CC:DD:EE:02"),
                    sampleDevice("AA:BB:CC:DD:EE:03"),
                ),
            )

            val devices = registry.load()

            assertEquals(3, devices.size)
            assertEquals(
                listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03"),
                devices.map { it.id },
            )
        }
    }

    @Test
    fun `覆盖保存只保留最后一次的内容`() {
        runBlocking {
            val registry = newRegistry()

            registry.save(listOf(sampleDevice("AA:BB:CC:DD:EE:01")))
            registry.save(listOf(sampleDevice("AA:BB:CC:DD:EE:02")))

            assertEquals("AA:BB:CC:DD:EE:02", registry.load().single().id)
        }
    }

    @Test
    fun `写入是原子的_目标文件始终是完整JSON且不留临时文件`() {
        runBlocking {
            val registry = newRegistry()
            val file = File(registry.filePath)

            registry.save(listOf(sampleDevice()))
            val before = file.readText(Charsets.UTF_8)

            // 连续写很多次，中途任何一次都不应该留下半截文件。
            for (i in 0 until 20) {
                registry.save(listOf(sampleDevice("AA:BB:CC:DD:EE:%02X".format(i))))
            }

            val after = file.readText(Charsets.UTF_8)
            assertTrue(before != after)
            assertEquals("AA:BB:CC:DD:EE:13", registry.load().single().id)
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `文件损坏时备份成bak并返回空列表`() {
        runBlocking {
            val registry = newRegistry()
            registry.save(listOf(sampleDevice()))
            val file = File(registry.filePath)

            file.writeText("{ 这不是合法 JSON ]]", Charsets.UTF_8)

            val devices = registry.load()

            assertTrue(devices.isEmpty())
            assertFalse(file.exists())
            assertTrue(File(registry.filePath + ".bak").exists())
        }
    }

    @Test
    fun `损坏后可以重新写入并恢复正常`() {
        runBlocking {
            val registry = newRegistry()
            File(registry.filePath).writeText("garbage", Charsets.UTF_8)

            assertTrue(registry.load().isEmpty())

            registry.save(listOf(sampleDevice()))
            assertEquals(1, registry.load().size)
        }
    }

    @Test
    fun `空文件不抛异常且不备份`() {
        runBlocking {
            val registry = newRegistry()
            val file = File(registry.filePath)
            file.writeText("", Charsets.UTF_8)

            assertTrue(registry.load().isEmpty())
            assertFalse(File(registry.filePath + ".bak").exists())
        }
    }

    @Test
    fun `缺必填字段时按损坏处理`() {
        runBlocking {
            val registry = newRegistry()
            // 缺必填的 id：C# 反序列化 required 成员会抛 JsonException，这里同样按损坏处理。
            File(registry.filePath).writeText("""[{"brand":"bambu"}]""", Charsets.UTF_8)

            assertTrue(registry.load().isEmpty())
            assertTrue(File(registry.filePath + ".bak").exists())
        }
    }

    @Test
    fun `主键重复时抛异常_大小写不敏感`() {
        StorageTestSupport.assertIllegalArgument {
            newRegistry().save(
                listOf(
                    sampleDevice("AA:BB:CC:DD:EE:FF"),
                    sampleDevice("aa:bb:cc:dd:ee:ff"),
                ),
            )
        }
    }

    @Test
    fun `主键为空时抛异常且不落盘`() {
        val registry = newRegistry()
        StorageTestSupport.assertIllegalArgument {
            registry.save(listOf(sampleDevice(" ")))
        }
        assertFalse(File(registry.filePath).exists())
    }

    @Test
    fun `校验失败不会覆盖已有文件`() {
        val registry = newRegistry()
        runBlocking {
            registry.save(listOf(sampleDevice("AA:BB:CC:DD:EE:01")))
        }

        StorageTestSupport.assertIllegalArgument {
            registry.save(
                listOf(
                    sampleDevice("AA:BB:CC:DD:EE:02"),
                    sampleDevice("AA:BB:CC:DD:EE:02"),
                ),
            )
        }

        runBlocking {
            assertEquals("AA:BB:CC:DD:EE:01", registry.load().single().id)
        }
    }

    @Test
    fun `并发保存不会破坏文件`() {
        runBlocking {
            val registry = newRegistry()

            List(8) { i ->
                async(Dispatchers.Default) {
                    registry.save(listOf(sampleDevice("AA:BB:CC:DD:EE:%02X".format(i))))
                }
            }.awaitAll()

            assertEquals(1, registry.load().size)
            assertTrue(StorageTestSupport.tmpFiles(tempFolder.root).isEmpty())
        }
    }

    @Test
    fun `兼容Csharp风格的devices_json_含注释尾随逗号与未知字段`() {
        runBlocking {
            val registry = newRegistry()
            File(registry.filePath).writeText(
                """
                [
                  {
                    "id": "AA:BB:CC:DD:EE:01",
                    "brand": "bambu",
                    "model": "X1C",
                    "serial": "SN-001",
                    "hostname": "x1c.local",
                    "displayName": "书房打印机",
                    "host": "192.168.1.50",
                    "port": 8883,
                    "enabled": false,
                    "notes": null,
                    "unknownFutureField": {"nested": [1, 2, 3]}
                  },
                  // C# 端允许注释与尾随逗号，Android 端读取时同样接受
                  {
                    "id": "AA:BB:CC:DD:EE:02",
                    "brand": "creality",
                    "enabled": true,
                  },
                ]
                """.trimIndent(),
                Charsets.UTF_8,
            )

            val devices = registry.load()

            assertEquals(2, devices.size)
            val first = devices[0]
            assertEquals("AA:BB:CC:DD:EE:01", first.id)
            assertEquals(Brands.BAMBU, first.brand)
            assertEquals("X1C", first.model)
            assertEquals("SN-001", first.serial)
            assertEquals("x1c.local", first.hostname)
            assertEquals("书房打印机", first.displayName)
            assertEquals("192.168.1.50", first.host)
            assertEquals(8883, first.port)
            assertFalse(first.enabled)
            assertNull(first.notes)

            // 省略的可选字段按 C# 的默认值补齐：enabled 默认 true，其余 null。
            val second = devices[1]
            assertEquals(Brands.CREALITY, second.brand)
            assertTrue(second.enabled)
            assertNull(second.model)
            assertNull(second.host)
            assertNull(second.port)
            assertNull(second.notes)
        }
    }

    @Test
    fun `输出为Csharp风格的camelCase_JSON且保留null字段`() {
        runBlocking {
            val registry = newRegistry()
            registry.save(listOf(Device(id = "AA:BB:CC:DD:EE:09", brand = Brands.CREALITY)))

            val text = File(registry.filePath).readText(Charsets.UTF_8)

            // 字段名 camelCase、枚举/字符串原样 UTF-8、布尔与默认值照写。
            assertTrue(text.contains("\"id\": \"AA:BB:CC:DD:EE:09\""))
            assertTrue(text.contains("\"brand\": \"creality\""))
            assertTrue(text.contains("\"enabled\": true"))
            // C# 默认不忽略 null 属性，Android 侧同样把 null 字段写出，保持文件结构稳定。
            assertTrue(text.contains("\"model\": null"))
            assertTrue(text.contains("\"serial\": null"))
            assertTrue(text.contains("\"hostname\": null"))
            assertTrue(text.contains("\"displayName\": null"))
            assertTrue(text.contains("\"host\": null"))
            assertTrue(text.contains("\"port\": null"))
            assertTrue(text.contains("\"notes\": null"))
            // 两空格缩进（C# WriteIndented 默认 2 空格）。
            assertTrue(text.contains("\n  {\n    \"id\":"))
        }
    }
}
