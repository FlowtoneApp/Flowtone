package ink.tenqui.flowtone.data.online

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderCollectionSessionCacheTest {
    @Test
    fun refreshDoesNotCancelExistingRequestAndKeepsNewestResult() = runBlocking {
        val cache = ProviderCollectionSessionCache<String>()
        val release = CompletableDeferred<Unit>()
        val old = async { cache.getOrLoad("provider") { release.await(); listOf("old") } }
        yield()
        val shared = async { cache.getOrLoad("provider") { error("must share") } }
        yield()
        assertEquals(listOf("new"), cache.refresh("provider") { listOf("new") })
        release.complete(Unit)
        assertEquals(listOf("old"), old.await())
        assertEquals(listOf("old"), shared.await())
        assertEquals(listOf("new"), cache.getOrLoad("provider") { error("must use refreshed cache") })
    }

    @Test
    fun failedRefreshRetainsPreviousResult() = runBlocking {
        val cache = ProviderCollectionSessionCache<String>()
        cache.getOrLoad("provider") { listOf("old") }
        try {
            cache.refresh("provider") { throw IllegalStateException("failure") }
        } catch (_: IllegalStateException) {
        }
        assertEquals(listOf("old"), cache.getOrLoad("provider") { error("must retain cache") })
        assertEquals(null, cache.refresh("provider") { null })
        assertEquals(listOf("old"), cache.getOrLoad("provider") { error("must retain cache") })
    }

    @Test
    fun concurrentAndRepeatedLoadsShareOneExecution() = runBlocking {
        val cache = ProviderCollectionSessionCache<String>()
        val release = CompletableDeferred<Unit>()
        var executions = 0
        val first = async {
            cache.getOrLoad("provider") {
                executions += 1
                release.await()
                listOf("song")
            }
        }
        yield()
        val second = async {
            cache.getOrLoad("provider") {
                executions += 1
                listOf("duplicate")
            }
        }

        release.complete(Unit)

        assertEquals(listOf("song"), first.await())
        assertEquals(listOf("song"), second.await())
        assertEquals(listOf("song"), cache.getOrLoad("provider") { listOf("later") })
        assertEquals(1, executions)
    }

    @Test
    fun artistCollectionCacheKeysIsolateGenerationsAndEvictStaleNullResults() = runBlocking {
        val cache = ProviderCollectionSessionCache<String>()
        val gen1Account0 = buildArtistCollectionCacheKey("ext.a", generation = 1, accountContextGeneration = 0, artistId = "u-1")
        val gen1Account1 = buildArtistCollectionCacheKey("ext.a", generation = 1, accountContextGeneration = 1, artistId = "u-1")
        val otherExt = buildArtistCollectionCacheKey("ext.b", generation = 1, accountContextGeneration = 0, artistId = "u-1")

        // Stale in-flight load returning null after account context change does not poison cache
        assertEquals(null, cache.getOrLoad(gen1Account0) { null })
        assertEquals(listOf("fresh-gen1-a0"), cache.getOrLoad(gen1Account0) { listOf("fresh-gen1-a0") })
        assertEquals(listOf("fresh-gen1-a1"), cache.getOrLoad(gen1Account1) { listOf("fresh-gen1-a1") })
        assertEquals(listOf("other-ext"), cache.getOrLoad(otherExt) { listOf("other-ext") })

        // Stopping/uninstalling ext.a clears all generation/account keys for ext.a without touching ext.b
        cache.clearMatching { it.startsWith("ext.a\u0000") }
        assertEquals(listOf("reloaded-a0"), cache.getOrLoad(gen1Account0) { listOf("reloaded-a0") })
        assertEquals(listOf("reloaded-a1"), cache.getOrLoad(gen1Account1) { listOf("reloaded-a1") })
        assertEquals(listOf("other-ext"), cache.getOrLoad(otherExt) { error("ext.b cache must remain intact") })
    }
}
