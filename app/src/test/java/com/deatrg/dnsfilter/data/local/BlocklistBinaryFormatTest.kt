package com.deatrg.dnsfilter.data.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlocklistBinaryFormatTest {

    @Test
    fun `round trip preserves domains`() {
        val domains = setOf("example.com", "ads.tracker.net", "xn--nxasmq6b.example")
        val decoded = BlocklistCacheManager.decodeBlocklistBinary(
            BlocklistCacheManager.encodeBlocklistBinary(domains)
        )
        assertEquals(domains, decoded)
    }

    @Test
    fun `empty set round trips`() {
        val decoded = BlocklistCacheManager.decodeBlocklistBinary(
            BlocklistCacheManager.encodeBlocklistBinary(emptySet())
        )
        assertEquals(emptySet<String>(), decoded)
    }

    @Test
    fun `bad magic is rejected`() {
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(setOf("example.com"))
        bytes[0] = 0x00
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(bytes))
    }

    @Test
    fun `truncated input is rejected`() {
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(setOf("example.com"))
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(bytes.copyOf(bytes.size - 2)))
    }

    @Test
    fun `trailing garbage is rejected`() {
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(setOf("example.com"))
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(bytes + byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `bad version is rejected`() {
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(setOf("example.com"))
        bytes[4] = 0x7F // VERSION 高字节置为非零
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(bytes))
    }

    @Test
    fun `oversized domain count is rejected`() {
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(setOf("example.com"))
        // COUNT 改为 0x7FFFFFFF，超过 BIN_MAX_DOMAINS 上限。
        bytes[8] = 0x7F
        bytes[9] = 0xFF.toByte()
        bytes[10] = 0xFF.toByte()
        bytes[11] = 0xFF.toByte()
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(bytes))
    }

    @Test
    fun `oversized single domain is rejected`() {
        // 单条超过 BIN_MAX_DOMAIN_BYTES(256)：编码端不做校验，解码端整表拒绝。
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(setOf("a".repeat(300)))
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(bytes))
    }

    @Test
    fun `zero length entry is rejected`() {
        val out = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(out)
        data.writeInt(BlocklistCacheManager.BIN_MAGIC)
        data.writeInt(BlocklistCacheManager.BIN_VERSION)
        data.writeInt(1)
        data.writeInt(0) // 条目长度 0 非法
        data.flush()
        assertNull(BlocklistCacheManager.decodeBlocklistBinary(out.toByteArray()))
    }

    @Test
    fun `streaming write matches array encode`() {
        val domains = setOf("example.com", "ads.tracker.net")
        val out = java.io.ByteArrayOutputStream()
        BlocklistCacheManager.writeBlocklistBinary(out, domains)
        assertArrayEquals(
            BlocklistCacheManager.encodeBlocklistBinary(domains),
            out.toByteArray()
        )
    }

    @Test
    fun `streaming decode round trips`() {
        val domains = setOf("example.com", "ads.tracker.net")
        val bytes = BlocklistCacheManager.encodeBlocklistBinary(domains)
        val decoded = BlocklistCacheManager.decodeBlocklistBinary(
            java.io.ByteArrayInputStream(bytes)
        )
        assertEquals(domains, decoded)
    }

    @Test
    fun `bin file names contain no path separators`() {
        listOf("1", "builtin_anti_ad").forEach { id ->
            val name = BlocklistCacheManager.cacheBinFileName(id)
            assertTrue(name.endsWith(".bin"))
            assertEquals(false, name.contains('/'))
        }
    }
}
