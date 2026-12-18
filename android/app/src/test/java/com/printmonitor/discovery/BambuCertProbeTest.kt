// BambuCertProbe 的单元测试：覆盖 CN 解析（纯字符串）与失败返回 null 的约定；
// 不真起 TLS 服务（对应 tests/PrintMonitor.Discovery.Tests/BambuCertProbeTests.cs）。
package com.printmonitor.discovery

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BambuCertProbeTest {

    @Test
    fun `从Subject解析出CN`() {
        val cases = listOf(
            "CN=0300AA000000001, O=Bambu Lab" to "0300AA000000001",
            "CN=01P00A000000000" to "01P00A000000000",
            "O=Bambu Lab, CN=0300AA000000001" to "0300AA000000001",
            "CN=0300AA000000001,O=Bambu Lab,C=CN" to "0300AA000000001",
            "  CN = 0300AA000000001 , O=Bambu Lab" to "0300AA000000001",
            "CN=\"0300AA000000001\", O=Bambu Lab" to "0300AA000000001",
            "cn=0300AA000000001" to "0300AA000000001",
            // 反斜杠转义的逗号不切分，且保留反斜杠（与 C# 版行为一致）
            "CN=A1\\, Mini, O=Bambu Lab" to "A1\\, Mini",
        )

        for ((subject, expected) in cases) {
            assertEquals("subject=$subject", expected, BambuCertProbe.extractCommonName(subject))
        }
    }

    @Test
    fun `没有CN时返回null`() {
        val cases = listOf<String?>(
            null,
            "",
            "   ",
            "O=Bambu Lab, C=CN",
            "CN=, O=Bambu Lab",
            "=0300AA000000001",
            "CN",
        )

        for (subject in cases) {
            assertNull("subject=$subject", BambuCertProbe.extractCommonName(subject))
        }
    }

    @Test
    fun `CN值为空时返回null`() {
        assertNull(BambuCertProbe.extractCommonName("CN=\"\", O=Bambu Lab"))
    }

    @Test
    fun `引号内的逗号不切分`() {
        assertEquals("X1, Y2", BambuCertProbe.extractCommonName("CN=\"X1, Y2\", O=Bambu Lab"))
    }

    @Test
    fun `读序列号失败时返回null且不抛异常`() = runBlocking {
        // 非法/空输入直接返回 null，不做 DNS/网络
        assertNull(BambuCertProbe.readSerial(null))
        assertNull(BambuCertProbe.readSerial(""))
        assertNull(BambuCertProbe.readSerial("   "))
        assertNull(BambuCertProbe.readSerial("not-an-ip"))
        assertNull(BambuCertProbe.readSerial("999.999.999.999"))

        // 192.0.2.0/24 是保留的文档网段，必然连不上（连接超时 2 秒）
        assertNull(BambuCertProbe.readSerial("192.0.2.123"))
    }

    @Test
    fun `默认端口是8883`() {
        assertEquals(8883, BambuCertProbe.BAMBU_PORT)
    }

    @Test
    fun `连接与握手超时符合约定`() {
        assertEquals(2_000L, BambuCertProbe.CONNECT_TIMEOUT_MS)
        assertEquals(3_000L, BambuCertProbe.HANDSHAKE_TIMEOUT_MS)
    }
}
