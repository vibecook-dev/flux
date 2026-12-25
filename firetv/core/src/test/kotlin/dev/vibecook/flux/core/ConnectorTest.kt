package dev.vibecook.flux.core

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorTest {
    private val token = "t".repeat(43)
    private val key = "k".repeat(43)
    private val server = MockWebServer()
    private val origin get() = server.url("/").text
    private val store = MemoryStore()
    private val connector = Connector(store, "Flux on Fire TV")
    private val claiming = CountDownLatch(1)

    /** A test that replaces it decides when the claim is answered. */
    private var claimed = CountDownLatch(0)

    @Before
    fun start() {
        // Knows the caller by the key it handed out, as flux-server does.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.url.encodedPath) {
                "/api/v1/server" -> {
                    val you = """, "you": {"login_name": "a", "display_name": "A", "role": "owner"}"""
                    val known = request.headers["X-Flux-Device"] == key
                    MockResponse(body = """{"name": "Den", "version": "1", "path": "lan"${if (known) you else ""}}""")
                }
                else -> {
                    claiming.countDown()
                    claimed.await(10, TimeUnit.SECONDS)
                    MockResponse(body = """{"key": "$key"}""")
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.close()

    @Test
    fun aPlainAddressConnectsAndIsSaved() = runTest {
        assertNull(connector.savedAddress())
        val connected = connector.connect(ServerAddress.parse(origin)) as Connector.Result.Connected
        assertEquals("Den", connected.info.name)
        assertEquals(SavedServer(origin), store.server)

        val saved = connector.savedAddress()!!
        assertEquals(origin, saved.origin.text)
        assertTrue(connector.connect(saved) is Connector.Result.Connected)
        assertEquals(1, store.saves)
    }

    @Test
    fun aLinkIsClaimedOnlyAfterReview() = runTest {
        val target = ServerAddress.parse("$origin/own#$token")
        val review = (connector.connect(target) as Connector.Result.NeedsReview).review
        assertTrue(review.claimsLink)
        assertEquals(1, server.requestCount)
        assertNull(store.server)

        val connected = connector.connect(target, review) as Connector.Result.Connected
        assertEquals("owner", connected.info.you?.role)
        assertEquals(SavedServer(origin, key), store.server)
        // Asked who it is, claimed, and asked again with the key.
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aKeyThatCouldNotBeSavedIsUsedInsteadOfTheSpentLink() = runTest {
        val target = ServerAddress.parse("$origin/own#$token")
        val review = (connector.connect(target) as Connector.Result.NeedsReview).review
        store.failing = true
        assertTrue(runCatching { connector.connect(target, review) }.exceptionOrNull() is IOException)

        store.failing = false
        val second = (connector.connect(target) as Connector.Result.NeedsReview).review
        assertFalse(second.claimsLink)
        connector.connect(target, second) as Connector.Result.Connected
        assertEquals(SavedServer(origin, key), store.server)
        val paths = List(server.requestCount) { server.takeRequest().url.encodedPath }
        assertEquals(1, paths.count { it == "/api/v1/owner/claim" })
    }

    @Test
    fun cancellingAClaimKeepsTheKey() = runTest {
        val target = ServerAddress.parse("$origin/own#$token")
        val review = (connector.connect(target) as Connector.Result.NeedsReview).review
        claimed = CountDownLatch(1)
        val attempt = launch { connector.connect(target, review) }
        runCurrent()
        assertTrue(claiming.await(10, TimeUnit.SECONDS))
        attempt.cancel()
        claimed.countDown()
        attempt.join()
        assertNull(store.server)

        // The link is spent, but the key it gave is here.
        val second = (connector.connect(target) as Connector.Result.NeedsReview).review
        assertFalse(second.claimsLink)
        connector.connect(target, second) as Connector.Result.Connected
        assertEquals(SavedServer(origin, key), store.server)
    }

    @Test
    fun droppingAnotherServersKeyNeedsReview() = runTest {
        store.server = SavedServer("http://other.example:8097", key)
        val target = ServerAddress.parse(origin)
        val review = (connector.connect(target) as Connector.Result.NeedsReview).review
        assertEquals(listOf("http://other.example:8097"), review.plan.displacedOrigins)
        // The other server's key must not reach this one.
        assertNull(server.takeRequest().headers["X-Flux-Device"])

        // Paired elsewhere since the review was shown: ask again.
        store.server = SavedServer("http://third.example", key)
        assertTrue(connector.connect(target, review) is Connector.Result.NeedsReview)
        assertEquals("http://third.example", store.server?.origin)
    }

    @Test
    fun anUnreadableStoreIsNotOverwritten() = runTest {
        store.server = SavedServer("http://other.example", key)
        store.failing = true
        assertTrue(runCatching { connector.connect(ServerAddress.parse(origin)) }.exceptionOrNull() is IOException)
        assertEquals(0, server.requestCount)
        assertEquals("http://other.example", store.server?.origin)
    }

    private class MemoryStore : ServerStore {
        var server: SavedServer? = null
        var failing = false
        var saves = 0

        override suspend fun load(): SavedServer? {
            if (failing && server != null) throw IOException("locked")
            return server
        }

        override suspend fun save(server: SavedServer?) {
            if (failing) throw IOException("full")
            this.server = server
            saves += 1
        }
    }
}
