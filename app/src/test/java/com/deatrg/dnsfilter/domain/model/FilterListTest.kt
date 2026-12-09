package com.deatrg.dnsfilter.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FilterListTest {

    @Test
    fun normalizedUrlKeyIgnoresSchemeAndHostCaseAndWhitespace() {
        assertEquals(
            FilterList.normalizedUrlKey("https://example.com/hosts.txt"),
            FilterList.normalizedUrlKey("  HTTPS://EXAMPLE.COM/hosts.txt  ")
        )
    }

    @Test
    fun normalizedUrlKeyKeepsPathCaseSensitive() {
        assertNotEquals(
            FilterList.normalizedUrlKey("https://example.com/Hosts.txt"),
            FilterList.normalizedUrlKey("https://example.com/hosts.txt")
        )
    }

    @Test
    fun normalizedUrlKeyDistinguishesPortAndQuery() {
        assertNotEquals(
            FilterList.normalizedUrlKey("https://example.com:8443/h"),
            FilterList.normalizedUrlKey("https://example.com/h")
        )
        assertNotEquals(
            FilterList.normalizedUrlKey("https://example.com/h?a=1"),
            FilterList.normalizedUrlKey("https://example.com/h?a=2")
        )
    }

    @Test
    fun normalizedUrlKeyFallsBackToTrimmedTextForMalformedUrls() {
        assertEquals("not a url", FilterList.normalizedUrlKey("  not a url  "))
    }
}
