package com.deatrg.dnsfilter.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class CountingInputStreamTest {

    @Test
    fun countsBytesAcrossReadOverloads() {
        val stream = CountingInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)), maxBytes = 100)
        val buffer = ByteArray(3)

        assertEquals(1, stream.read())
        assertEquals(3, stream.read(buffer))
        assertEquals(5, stream.read())
        assertEquals(-1, stream.read())
        assertEquals(5L, stream.bytesRead)
    }

    @Test
    fun throwsOnceLimitIsExceeded() {
        val stream = CountingInputStream(ByteArrayInputStream(ByteArray(16)), maxBytes = 8)
        val buffer = ByteArray(16)

        assertThrows(IOException::class.java) {
            stream.read(buffer)
        }
        assertEquals(16L, stream.bytesRead)
    }

    @Test
    fun readingExactlyUpToLimitIsAllowed() {
        val stream = CountingInputStream(ByteArrayInputStream(ByteArray(8)), maxBytes = 8)
        val buffer = ByteArray(8)

        assertEquals(8, stream.read(buffer))
        assertEquals(-1, stream.read())
        assertEquals(8L, stream.bytesRead)
    }
}
