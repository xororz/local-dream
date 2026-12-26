package io.github.xororz.localdream.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAddressTest {
    @Test
    fun parsesOptionalControlPortAndKeepsIpv6Brackets() {
        assertEquals("host.local:8808", RemoteAddress.parse(" Host.local ").toString())
        assertEquals("10.0.2.2:80", RemoteAddress.parse("10.0.2.2:80").toString())
        assertEquals("[::1]:8808", RemoteAddress.parse("::1").toString())
        assertEquals("[::1]:8081", RemoteAddress.parse("[::1]:8081").toString())
    }

    @Test
    fun onlyExplicitLoopbackAddressesSkipPermission() {
        for (input in listOf("127.0.0.1", "127.9.8.7:8081", "LOCALHOST:80", "::1", "[0:0:0:0:0:0:0:1]:8081")) {
            assertTrue(input, requireNotNull(RemoteAddress.parse(input)).isLoopback)
        }
        for (input in listOf("0.0.0.0", "10.0.2.2", "127.1.2.3.local", "localhost.lan", "127.0.0.256", "[fd00::1]")) {
            assertFalse(input, requireNotNull(RemoteAddress.parse(input)).isLoopback)
        }
    }

    @Test
    fun rejectsInvalidAddressesBeforeRequestingPermission() {
        for (input in listOf("", "host:", "host:0", "host:65536", "host:abc", "http://host", "a@b", "host/path")) {
            assertNull(input, RemoteAddress.parse(input))
        }
    }
}
