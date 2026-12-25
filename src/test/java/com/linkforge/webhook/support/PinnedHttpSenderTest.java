package com.linkforge.webhook.support;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PinnedHttpSenderTest {

    @Test
    void normalizeHostStripsIpv6BracketsOnly() {
        assertEquals("2606:4700:4700::1111", PinnedHttpSender.normalizeHost("[2606:4700:4700::1111]"));
        assertEquals("2606:4700:4700::1111", PinnedHttpSender.normalizeHost("2606:4700:4700::1111"));
        assertEquals("example.com", PinnedHttpSender.normalizeHost("example.com"));
        assertNull(PinnedHttpSender.normalizeHost(null));
    }

    @Test
    void pinnedDnsResolverMatchesBracketedAndUnbracketedIpv6Literals() throws Exception {
        URI uri = URI.create("https://[2606:4700:4700::1111]/hook");
        assertEquals("[2606:4700:4700::1111]", uri.getHost(), "URI.getHost preserves brackets");

        InetAddress[] pinned = new InetAddress[]{InetAddress.getByName("2606:4700:4700::1111")};
        PinnedHttpSender.PinnedDnsResolver resolver =
                new PinnedHttpSender.PinnedDnsResolver(uri.getHost(), pinned);

        // Apache HttpClient passes the unbracketed IPv6 literal to DnsResolver.resolve
        assertArrayEquals(pinned, resolver.resolve("2606:4700:4700::1111"));
        // Bracketed form also resolves cleanly
        assertArrayEquals(pinned, resolver.resolve("[2606:4700:4700::1111]"));
        assertEquals("2606:4700:4700::1111", resolver.resolveCanonicalHostname("2606:4700:4700::1111"));

        // Case-insensitive match for hex letters in IPv6 literals
        InetAddress[] hexPinned = new InetAddress[]{InetAddress.getByName("2606:4700:4700::abcd")};
        PinnedHttpSender.PinnedDnsResolver hexResolver =
                new PinnedHttpSender.PinnedDnsResolver("[2606:4700:4700::ABCD]", hexPinned);
        assertArrayEquals(hexPinned, hexResolver.resolve("2606:4700:4700::abcd"));
        assertArrayEquals(hexPinned, hexResolver.resolve("[2606:4700:4700::abcd]"));
    }

    @Test
    void pinnedDnsResolverRejectsUnpinnedHosts() throws Exception {
        InetAddress[] pinned = new InetAddress[]{InetAddress.getByName("2606:4700:4700::1111")};
        PinnedHttpSender.PinnedDnsResolver resolver =
                new PinnedHttpSender.PinnedDnsResolver("[2606:4700:4700::1111]", pinned);

        assertThrows(UnknownHostException.class, () -> resolver.resolve("::1"));
        assertThrows(UnknownHostException.class, () -> resolver.resolve("[::1]"));
        assertThrows(UnknownHostException.class, () -> resolver.resolve("2606:4700:4700::1001"));
        assertThrows(UnknownHostException.class, () -> resolver.resolve("other.example.com"));
        assertThrows(UnknownHostException.class, () -> resolver.resolveCanonicalHostname("other.example.com"));
    }
}
