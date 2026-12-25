package com.linkforge.webhook.support;

import com.linkforge.common.exception.BizException;
import com.linkforge.config.LinkForgeProperties;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WebhookTargetGuardTest {

    private static final String PUBLIC_IP = "93.184.216.34"; // literal, no DNS

    @Test
    void schemeAndUserinfoRulesAlwaysApply() {
        WebhookTargetGuard guard = guard(new LinkForgeProperties(), PUBLIC_IP);
        assertBlocked(guard, "ftp://example.com/hook");
        assertBlocked(guard, "http://user:pass@example.com/hook");
        assertBlocked(guard, "http://user:pass@10.0.0.1/hook");
        assertNotBlocked(guard, "https://example.com/hook");
        assertNotBlocked(guard, "http://example.com/hook");
    }

    @Test
    void privateAndSpecialPurposeIpsAreBlocked() throws Exception {
        String[] blocked = {"127.0.0.1", "10.0.0.7", "192.168.1.1", "172.16.5.5",
                "169.254.169.254", "100.64.0.13", "0.0.0.0", "::1", "fe80::1", "fd00::5", "ff02::1"};
        for (String ip : blocked) {
            WebhookTargetGuard guard = guard(new LinkForgeProperties(), ip);
            assertNotNull(guard.violationOf("http://target.test/hook"), "expected blocked: " + ip);
        }
    }

    @Test
    void ipv4MappedIpv6FallsBackToV4Rules() throws Exception {
        InetAddress mapped = InetAddress.getByName("::ffff:127.0.0.1");
        WebhookTargetGuard guard = guard(new LinkForgeProperties(), mapped.getHostAddress());
        assertNotNull(guard.violationOf("http://target.test/hook"),
                "::ffff:127.0.0.1 must not slip through as IPv6");
    }

    @Test
    void allowPrivateTargetsEscapeHatchOnlySkipsIpChecks() {
        LinkForgeProperties properties = new LinkForgeProperties();
        properties.getWebhook().setAllowPrivateTargets(true);
        WebhookTargetGuard guard = guard(properties, "127.0.0.1");

        assertNotBlocked(guard, "http://127.0.0.1:9/hook"); // the IT stub case
        assertBlocked(guard, "ftp://example.com/hook");      // scheme rules stay unconditional
        assertBlocked(guard, "http://user:pass@127.0.0.1/hook");
    }

    @Test
    void unresolvableHostsAreBlocked() {
        WebhookTargetGuard guard = new WebhookTargetGuard(new LinkForgeProperties()) {
            @Override
            InetAddress[] resolveHost(String host) throws UnknownHostException {
                throw new UnknownHostException(host);
            }
        };
        assertBlocked(guard, "https://no-such-host.invalid/hook");
    }

    @Test
    void extendedV4BlocksAreEnforced() throws Exception {
        // Bw2-N6: 0.0.0.0/8, 198.18.0.0/15, 240.0.0.0/4 (incl. broadcast)
        for (String ip : new String[]{"0.1.2.3", "198.18.0.1", "198.19.255.255", "240.0.0.1", "255.255.255.255"}) {
            WebhookTargetGuard guard = guard(new LinkForgeProperties(), ip);
            assertNotNull(guard.violationOf("http://target.test/hook"), "expected blocked: " + ip);
        }
    }

    @Test
    void embeddedIpv4FormsFallBackToV4Rules() throws Exception {
        // Bw2-N6: NAT64, 6to4 and IPv4-compatible wrapping of private addresses
        for (String literal : new String[]{"64:ff9b::a9fe:a9fe", "2002:7f00:1::1", "::127.0.0.1"}) {
            WebhookTargetGuard guard = guard(new LinkForgeProperties(), InetAddress.getByName(literal).getHostAddress());
            assertNotNull(guard.violationOf("http://target.test/hook"), "expected blocked: " + literal);
        }
    }

    @Test
    void nat64WellKnownPrefixIsBlockedUnconditionally() throws Exception {
        // P2-B #8a: reject all well-known NAT64 (64:ff9b::/96), even when the embedded IPv4 is public
        for (String literal : new String[]{"64:ff9b::808:808", "64:ff9b::a9fe:a9fe", "64:ff9b::7f00:1"}) {
            WebhookTargetGuard guard = guard(new LinkForgeProperties(), literal);
            assertNotNull(guard.violationOf("http://target.test/hook"),
                    "NAT64 64:ff9b::/96 must be blocked unconditionally: " + literal);
        }
    }

    @Test
    void reservedAndTranslationIpv6RangesAreBlocked() throws Exception {
        // P2-B #8a: SIIT IPv4-translated (::ffff:0:0:0/96), local-use NAT64 (64:ff9b:1::/48),
        // well-known NAT64 (64:ff9b::/96), Teredo (2001::/32), Discard-Only (100::/64),
        // and Documentation (2001:db8::/32).
        String[] blocked = {
                "::ffff:0:127.0.0.1",
                "::ffff:0:8.8.8.8",
                "64:ff9b:1::1",
                "64:ff9b:1:abcd::7f00:1",
                "64:ff9b::8.8.8.8",
                "2001::1",
                "2001:0:4136:e378:8000:63bf:3fff:fdd2",
                "100::1",
                "100::ffff:ffff",
                "2001:db8::1",
                "2001:db8:abcd::42"
        };
        for (String literal : blocked) {
            WebhookTargetGuard guard = guard(new LinkForgeProperties(), literal);
            assertNotNull(guard.violationOf("https://target.test/hook"),
                    "expected reserved/translation IPv6 to be blocked: " + literal);
        }
    }

    @Test
    void publicIpv6AddressesRemainAllowed() {
        for (String literal : new String[]{
                "2606:4700:4700::1111",
                "2001:4860:4860::8888",
                "2a00:1450:4001:800::200e"
        }) {
            WebhookTargetGuard guard = guard(new LinkForgeProperties(), literal);
            assertNull(guard.violationOf("https://target.test/hook"),
                    "expected public IPv6 to be allowed: " + literal);
        }
        // Bracketed public IPv6 literal URL through the real guard (no DNS lookup needed for IP literal)
        WebhookTargetGuard realGuard = new WebhookTargetGuard(new LinkForgeProperties());
        WebhookTargetGuard.ResolvedAddresses resolved =
                realGuard.resolveForSend("https://[2606:4700:4700::1111]/hook");
        assertNull(resolved.violationReason(), "bracketed public IPv6 literal URL must be allowed");
        assertNotNull(resolved.pinned());
    }

    @Test
    void blockedReasonDoesNotEchoResolvedAddresses() {
        WebhookTargetGuard guard = guard(new LinkForgeProperties(), "127.0.0.1");
        try {
            guard.check("http://loopback.test/hook");
            org.junit.jupiter.api.Assertions.fail("expected BizException");
        } catch (BizException ex) {
            assertFalse(String.valueOf(ex.getMessage()).contains("127.0.0.1"),
                    "the 400 body must not echo resolved IPs: " + ex.getMessage());
        }
    }

    @Test
    void checkRaisesBizExceptionOnBlockedTarget() {
        WebhookTargetGuard guard = guard(new LinkForgeProperties(), "127.0.0.1");
        assertThrows(BizException.class, () -> guard.check("http://loopback.test/hook"));
        assertDoesNotThrow(() -> guard.check("https://public.test/hook"));
    }

    private WebhookTargetGuard guard(LinkForgeProperties properties, String... answers) {
        return new WebhookTargetGuard(properties) {
            @Override
            InetAddress[] resolveHost(String host) throws UnknownHostException {
                // hosts named public* resolve to a literal public IP, the rest to the canned answers
                String[] picked = host.startsWith("public") ? new String[]{PUBLIC_IP} : answers;
                InetAddress[] addresses = new InetAddress[picked.length];
                for (int i = 0; i < picked.length; i++) {
                    addresses[i] = InetAddress.getByName(picked[i]); // literal IPs: no DNS
                }
                return addresses;
            }
        };
    }

    private void assertBlocked(WebhookTargetGuard guard, String url) {
        assertNotNull(guard.violationOf(url), "expected blocked: " + url);
    }

    private void assertNotBlocked(WebhookTargetGuard guard, String url) {
        assertNull(guard.violationOf(url), "expected allowed: " + url);
    }
}
