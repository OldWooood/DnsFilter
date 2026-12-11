package com.deatrg.dnsfilter.data.local

import android.content.ContextWrapper
import com.deatrg.dnsfilter.domain.model.FilterList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class BlocklistCacheManagerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun futureTimestampIsInvalidAndRequiresValidation() = runBlocking {
        var now = 10_000_000L
        val root = temporaryFolder.newFolder("future")
        val manager = BlocklistCacheManager(TestContext(root), clock = { now })
        val list = list("future")

        manager.saveBlocklist(list, setOf("example.com"))
        assertFalse(manager.needsUpdate(list))

        now -= 1L
        assertTrue(manager.needsUpdate(list))

        now = 10_000_000L + TimeUnit.HOURS.toMillis(24)
        assertTrue(manager.needsUpdate(list))
    }

    @Test
    fun parallelMetadataUpdatesPreserveEveryEntry() = runBlocking {
        val root = temporaryFolder.newFolder("parallel")
        val manager = BlocklistCacheManager(TestContext(root))
        val lists = (1..12).map { index -> list("list-$index") }

        coroutineScope {
            lists.mapIndexed { index, list ->
                async(Dispatchers.IO) {
                    manager.saveBlocklist(list, setOf("domain-$index.example"))
                }
            }.awaitAll()
        }

        val json = JSONObject(File(root, "blocklist_cache/cache_meta.json").readText())
        lists.forEach { list ->
            assertTrue("missing ${list.id}", json.has(list.id))
        }
        val reloaded = BlocklistCacheManager(TestContext(root))
        lists.forEach { list -> assertNotNull(reloaded.getLastUpdated(list)) }
    }

    @Test
    fun failedReplacementPropagatesAndKeepsPreviousBinary() = runBlocking {
        val root = temporaryFolder.newFolder("failure")
        val manager = BlocklistCacheManager(TestContext(root))
        val list = list("list")
        manager.saveBlocklist(list, setOf("old.example"))
        File(root, "blocklist_cache/${BlocklistCacheManager.cacheBinTmpFileName(list.id)}").mkdirs()

        try {
            manager.saveBlocklist(list, setOf("new.example"))
            fail("save failure must propagate")
        } catch (_: IOException) {
            // Expected: 调用方会将该列表标记为失败。
        }

        assertEquals(setOf("old.example"), manager.loadBlocklist(list))
    }

    private fun list(id: String): FilterList {
        return FilterList(id = id, name = id, url = "https://example.com/$id")
    }

    private class TestContext(private val root: File) : ContextWrapper(null) {
        override fun getCacheDir(): File = root
    }
}
