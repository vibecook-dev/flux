package dev.vibecook.flux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAddressTest {
    @Test
    fun readsOwnerLinksAndIpv6() {
        val link = ServerAddress.parse("  HTTPS://Cinema.Local:443/own#a_-123\n")
        assertEquals("https://cinema.local", link.origin.text)
        assertEquals("a_-123", link.token)
        assertFalse("A token must not reach a log", "a_-123" in link.toString())
        val local = ServerAddress.parse("http://[::1]:8096/")
        assertEquals("http://[::1]:8096", local.origin.text)
        assertNull(local.token)
        assertEquals(ServerAddress.parse("http://example.com:80"), ServerAddress.parse("http://example.com/"))
        assertNotEquals(ServerAddress.parse("http://a/own#x"), ServerAddress.parse("http://a"))
    }

    @Test
    fun rejectsAmbiguousAddressesAndMalformedLinks() {
        for (address in listOf(
            "", "cinema.local", "ftp://a", "http://", "http:a", "http:/a", "https://a b", "https://a\\b",
            "https://user:pass@a", "http://a:", "http://a:0", "http://a:65536", "http://a/foo", "http://a?key=x",
            "https://a/#fragment", "http://a/own", "http://a/own#", "http://a/own?token=x", "http://a/own#a+b",
            "http://a/own#abc%2F",
        )) {
            assertThrows(address, FluxException.InvalidAddress::class.java) { ServerAddress.parse(address) }
        }
    }

    @Test
    fun originChangesNeverCarryCredentials() {
        val original = ServerAddress.parse("https://cinema.local")
        val saved = SavedServer(original.origin.text, "device")
        val same = ConnectionPlan(original, saved, null)
        assertEquals("device", same.key)
        assertFalse(same.requiresConfirmation)
        for (address in listOf("http://cinema.local", "https://cinema.local:8443", "https://other.local")) {
            val target = ServerAddress.parse(address)
            val plan = ConnectionPlan(target, saved, null)
            assertNull(plan.key)
            assertEquals(listOf("https://cinema.local"), plan.displacedOrigins)
            assertTrue(plan.requiresConfirmation)
            assertFalse(ConnectionPlan(target, saved.copy(key = null), null).requiresConfirmation)
        }
    }

    @Test
    fun pendingKeyIsBoundToItsOrigin() {
        val target = ServerAddress.parse("https://cinema.local/own#one-time")
        val pending = SavedServer(target.origin.text, "fresh")
        val old = SavedServer(target.origin.text, "old")
        val retry = ConnectionPlan(target, old, pending)
        assertEquals("fresh", retry.key)
        assertTrue(retry.requiresConfirmation)
        val other = ConnectionPlan(ServerAddress.parse("https://other.local"), old, pending)
        assertNull(other.key)
        assertEquals(listOf("https://cinema.local"), other.displacedOrigins)
        assertFalse("fresh" in pending.toString())
    }

    @Test
    fun ownerLinkIsOnlyClaimedWhenAnonymous() {
        val plan = ConnectionPlan(ServerAddress.parse("https://host/own#secret"), null, null)
        fun server(role: String?) = ServerInfo("Flux", "1", "", role?.let { ServerIdentity("t", "Test", it) })
        assertEquals("secret", plan.claimToken(server(null)))
        for (role in listOf("owner", "admin", "viewer", "guest", "kid")) assertNull(plan.claimToken(server(role)))
    }
}
