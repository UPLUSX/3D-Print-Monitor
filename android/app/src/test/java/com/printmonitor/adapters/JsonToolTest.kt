// JsonTool 的宽松取值/合并语义测试（对应 C# JsonTool.cs；C# 测试里只覆盖了 Merge，
// 这里补齐 ReadDouble/ReadInt/ReadLong/ReadString 的边界，防止移植时改变行为）。
package com.printmonitor.adapters

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonToolTest {

    @Test
    fun `readDouble_数字与字符串都能读`() {
        assertEquals(28.0, JsonTool.readDouble(JsonPrimitive(28))!!, 0.0)
        assertEquals(239.90625, JsonTool.readDouble(JsonPrimitive(239.90625))!!, 0.0)
        assertEquals(220.38, JsonTool.readDouble(JsonPrimitive("220.380000"))!!, 0.0)
        // C# NumberStyles.Float 允许首尾空白。
        assertEquals(220.38, JsonTool.readDouble(JsonPrimitive(" 220.38 "))!!, 0.0)
        assertEquals(1000.0, JsonTool.readDouble(JsonPrimitive("1e3"))!!, 0.0)

        assertNull(JsonTool.readDouble(JsonPrimitive("abc")))
        assertNull(JsonTool.readDouble(JsonPrimitive("")))
        assertNull(JsonTool.readDouble(JsonPrimitive(true)))
        assertNull(JsonTool.readDouble(JsonNull))
        assertNull(JsonTool.readDouble(null))
        assertNull(JsonTool.readDouble(JsonObject(emptyMap<String, JsonElement>())))
    }

    @Test
    fun `readInt_readLong_四舍五入远离零`() {
        assertEquals(3L, JsonTool.readInt(JsonPrimitive("2.5"))!!.toLong())
        assertEquals(-3L, JsonTool.readInt(JsonPrimitive("-2.5"))!!.toLong())
        assertEquals(3L, JsonTool.readInt(JsonPrimitive(2.6))!!.toLong())
        assertEquals(2L, JsonTool.readInt(JsonPrimitive(2.4))!!.toLong())
        assertNull(JsonTool.readInt(JsonPrimitive("NaN")))
        assertNull(JsonTool.readInt(JsonPrimitive("Infinity")))
        assertNull(JsonTool.readInt(JsonPrimitive("abc")))

        assertEquals(1797094565L, JsonTool.readLong(JsonPrimitive(1797094565.0))!!)
        assertEquals(1797094566L, JsonTool.readLong(JsonPrimitive("1797094565.6"))!!)
        // 创想 printStartTime 这种必须是整数秒，不能因浮点截断丢秒。
        assertEquals(1797094565L, JsonTool.readLong(JsonPrimitive("1797094565.0"))!!)
    }

    @Test
    fun `readString_数字与布尔也转成字符串`() {
        assertEquals("abc", JsonTool.readString(JsonPrimitive("abc")))
        assertEquals("123", JsonTool.readString(JsonPrimitive(123)))
        assertEquals("true", JsonTool.readString(JsonPrimitive(true)))
        assertNull(JsonTool.readString(JsonNull))
        assertNull(JsonTool.readString(null))
        assertNull(JsonTool.readString(JsonObject(emptyMap<String, JsonElement>())))
    }

    @Test
    fun `merge_字典递归合并_列表整体替换_null覆盖`() {
        val target = LinkedHashMap<String, JsonElement>()
        JsonTool.merge(target, JsonTool.tryParseObject("""{"a":{"b":1,"c":null},"list":[1,2,3],"x":1}""")!!)
        JsonTool.merge(target, JsonTool.tryParseObject("""{"a":{"c":2,"d":3},"list":[7],"x":null}""")!!)

        val a = target["a"] as JsonObject
        assertEquals(1L, JsonTool.readInt(a["b"])!!.toLong())
        assertEquals(2L, JsonTool.readInt(a["c"])!!.toLong())
        assertEquals(3L, JsonTool.readInt(a["d"])!!.toLong())
        assertEquals(1, (target["list"] as kotlinx.serialization.json.JsonArray).size)
        assertTrue(target["x"] is JsonNull)
    }

    @Test
    fun `parse_非法文本与根不是对象时返回_null`() {
        assertNull(JsonTool.tryParseObject("not json"))
        assertNull(JsonTool.tryParseObject(""))
        assertNull(JsonTool.tryParseObject("[1,2,3]"))
        assertNull(JsonTool.tryParseObject("null"))
        assertNull(JsonTool.tryParseObject("\"text\""))
        assertNotNull(JsonTool.tryParseObject("{}"))
        assertNotNull(JsonTool.tryParseObject("""{"a":1}"""))
    }

    @Test
    fun `toJsonString_保留插入顺序`() {
        val target = LinkedHashMap<String, JsonElement>()
        JsonTool.merge(target, JsonTool.tryParseObject("""{"b":2,"a":1}""")!!)
        assertEquals("""{"b":2,"a":1}""", JsonTool.toJsonString(target))
    }
}
