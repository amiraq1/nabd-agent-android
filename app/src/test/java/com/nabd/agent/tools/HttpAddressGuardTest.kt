package com.nabd.agent.tools

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.URI

class HttpAddressGuardTest {
    private val realDns = HttpAddressGuard()

    @Test
    fun blocksLoopbackAndPrivateIpv4() {
        listOf("http://127.0.0.1", "http://10.2.3.4", "http://192.168.1.4", "http://172.20.0.2")
            .forEach { assertNull("must block $it", realDns.resolvePublicAddresses(URI(it))) }
    }

    @Test
    fun blocksLocalhostAndPrivateIpv6() {
        assertNull(realDns.resolvePublicAddresses(URI("http://localhost")))
        assertNull(realDns.resolvePublicAddresses(URI("http://[::1]/")))
        assertNull(realDns.resolvePublicAddresses(URI("http://[fc00::1]/")))
    }

    @Test
    fun blocksUnsupportedSchemesAndEmbeddedCredentials() {
        assertNull(realDns.resolvePublicAddresses(URI("file:///etc/passwd")))
        assertNull(realDns.resolvePublicAddresses(URI("http://user:pass@example.com/")))
    }

    @Test
    fun rejectsHostWithAnyPrivateDnsAnswer() {
        val mixedDns = HttpAddressGuard { arrayOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1")) }
        assertNull(mixedDns.resolvePublicAddresses(URI("https://example.test")))
    }

    @Test
    fun acceptsPublicIpv4FromInjectedDns() {
        val publicDns = HttpAddressGuard { arrayOf(InetAddress.getByName("93.184.216.34")) }
        assertNotNull(publicDns.resolvePublicAddresses(URI("https://example.test/path")))
    }
}
