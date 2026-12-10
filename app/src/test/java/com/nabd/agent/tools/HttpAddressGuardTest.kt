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
        listOf("https://127.0.0.1", "https://10.2.3.4", "https://192.168.1.4", "https://172.20.0.2")
            .forEach { assertNull("must block $it", realDns.resolvePublicAddresses(URI(it))) }
    }

    @Test
    fun blocksLocalhostAndPrivateIpv6() {
        assertNull(realDns.resolvePublicAddresses(URI("https://localhost")))
        assertNull(realDns.resolvePublicAddresses(URI("https://[::1]/")))
        assertNull(realDns.resolvePublicAddresses(URI("https://[fc00::1]/")))
    }

    @Test
    fun blocksUnsupportedSchemesAndEmbeddedCredentials() {
        assertNull(realDns.resolvePublicAddresses(URI("file:///etc/passwd")))
        assertNull(realDns.resolvePublicAddresses(URI("https://user:pass@example.com/")))
        assertNull(realDns.resolvePublicAddresses(URI("http://example.com/")))
    }

    @Test
    fun acceptsOnlyHttpsAndAllowedWebPorts() {
        val publicDns = HttpAddressGuard { arrayOf(InetAddress.getByName("93.184.216.34")) }

        listOf("https://example.test/", "https://example.test:443/", "https://example.test:8443/")
            .forEach { assertNotNull("must pass: $it", publicDns.resolvePublicAddresses(URI(it))) }

        listOf(
            "http://example.test/",
            "https://example.test:80/",
            "https://example.test:22/",
            "https://example.test:6379/",
            "https://example.test:8080/",
            "https://example.test:99999/"
        ).forEach { assertNull("must be rejected: $it", publicDns.resolvePublicAddresses(URI(it))) }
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
