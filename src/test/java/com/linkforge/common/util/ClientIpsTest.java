package com.linkforge.common.util;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ClientIpsTest {

    @Test
    void ignoresXffWhenTrustDisabled() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.10");
        request.addHeader("X-Forwarded-For", "198.51.100.1, 203.0.113.5");

        assertEquals("192.0.2.10", ClientIps.resolve(request, false));
    }

    @Test
    void selectsRightmostEntryIgnoringSpoofedLeftmost() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Forwarded-For", "1.1.1.1, 198.51.100.2, 203.0.113.9");

        assertEquals("203.0.113.9", ClientIps.resolve(request, true));
    }

    @Test
    void selectsRightmostEntryAcrossMultipleXffHeaders() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Forwarded-For", "1.1.1.1, 2.2.2.2");
        request.addHeader("X-Forwarded-For", "203.0.113.42");

        assertEquals("203.0.113.42", ClientIps.resolve(request, true));
    }

    @Test
    void skipsTrailingBlankEntriesInXff() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Forwarded-For", "1.1.1.1, 203.0.113.7,  , \t ");

        assertEquals("203.0.113.7", ClientIps.resolve(request, true));
    }

    @Test
    void fallsBackToRemoteAddrWhenRightmostEntryIsInvalidEvenIfLeftmostLooksValid() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.55");
        request.addHeader("X-Forwarded-For", "1.1.1.1, not-an-ip");

        assertEquals("192.0.2.55", ClientIps.resolve(request, true));
    }

    @Test
    void fallsBackToRemoteAddrOnOversizedGarbageHostnamesAndControlChars() {
        String[] badHeaders = {
                "a".repeat(200),
                "1.1.1.1, " + "x".repeat(80),
                "evil.example.com",
                "203.0.113.1:8080",
                "999.999.999.999",
                "01.02.03.04",
                "203.0.113.1\r\nX-Injected: 1",
                "203.0.113.1\n",
                "203.0.113.1\u0000",
                "203.0.113.1 203.0.113.2",
                "[192.0.2.1]",
                "192.0.2.1%eth0",
                "fe80::1%",
                "fe80::1%bad zone",
                "fe80::1%eth0%extra"
        };
        for (String header : badHeaders) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setRemoteAddr("192.0.2.99");
            request.addHeader("X-Forwarded-For", header);
            assertEquals("192.0.2.99", ClientIps.resolve(request, true),
                    "invalid XFF must fall back to remoteAddr: " + header);
        }
    }

    @Test
    void handlesIpv6LiteralsOptionalBracketsAndZones() {
        assertEquals("2001:db8::1", resolveWithXff("1.1.1.1, 2001:db8::1"));
        assertEquals("::1", resolveWithXff("::1"));
        assertEquals("::ffff:192.0.2.1", resolveWithXff("::ffff:192.0.2.1"));
        assertEquals("2001:db8::1", resolveWithXff("[2001:db8::1]"));
        assertEquals("fe80::1", resolveWithXff("fe80::1%eth0"));
        assertEquals("fe80::1", resolveWithXff("[fe80::1%eth0]"));
    }

    @Test
    void clampsRemoteAddrTo64Chars() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        String longRemote = "r".repeat(90);
        request.setRemoteAddr(longRemote);

        String resolved = ClientIps.resolve(request, false);
        assertEquals(ClientIps.MAX_IP_LENGTH, resolved.length());
        assertEquals(longRemote.substring(0, ClientIps.MAX_IP_LENGTH), resolved);
    }

    @Test
    void handlesMissingOrBlankXffAndNullRequest() {
        assertNull(ClientIps.resolve(null, true));

        MockHttpServletRequest noHeader = new MockHttpServletRequest();
        noHeader.setRemoteAddr("192.0.2.1");
        assertEquals("192.0.2.1", ClientIps.resolve(noHeader, true));

        MockHttpServletRequest blankHeader = new MockHttpServletRequest();
        blankHeader.setRemoteAddr("192.0.2.2");
        blankHeader.addHeader("X-Forwarded-For", " , \t ");
        assertEquals("192.0.2.2", ClientIps.resolve(blankHeader, true));
    }

    @Test
    void fallsBackToGetHeaderWhenGetHeadersReturnsNull() {
        HttpServletRequest mockReq = mock(HttpServletRequest.class);
        when(mockReq.getHeaders("X-Forwarded-For")).thenReturn(null);
        when(mockReq.getHeader("X-Forwarded-For")).thenReturn("1.1.1.1, 203.0.113.88");
        when(mockReq.getRemoteAddr()).thenReturn("127.0.0.1");

        assertEquals("203.0.113.88", ClientIps.resolve(mockReq, true));
    }

    private static String resolveWithXff(String xff) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        request.addHeader("X-Forwarded-For", xff);
        return ClientIps.resolve(request, true);
    }
}
