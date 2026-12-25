package com.linkforge.common.util;

import com.google.common.net.InetAddresses;
import jakarta.servlet.http.HttpServletRequest;

import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

public final class ClientIps {

    /** Matches VARCHAR(64) on lf_click_log.ip and lf_refresh_token.ip. */
    public static final int MAX_IP_LENGTH = 64;
    private static final int MAX_RAW_CANDIDATE_LENGTH = 128;

    private ClientIps() {
    }

    /**
     * X-Forwarded-For is only honored behind a trusted reverse proxy (trustXff=true);
     * by default clients can spoof that header and bypass per-IP limits, so the
     * socket address wins.
     *
     * <p>When {@code trustXff} is enabled, the <b>rightmost</b> non-blank entry is
     * selected (the peer address appended by the trusted proxy, never the spoofable
     * leftmost client-supplied prefix), validated strictly as an IPv4 or IPv6 literal
     * without DNS lookups, normalized (stripping optional IPv6 brackets and zone IDs),
     * and clamped to {@value #MAX_IP_LENGTH} characters. Any invalid candidate falls
     * back to {@code request.getRemoteAddr()} (never scanning left into untrusted entries).
     */
    public static String resolve(HttpServletRequest request, boolean trustXff) {
        if (request == null) {
            return null;
        }
        if (trustXff) {
            String candidate = extractRightmostXffEntry(request);
            if (candidate != null) {
                String validIp = parseIpLiteral(candidate);
                if (validIp != null) {
                    return validIp;
                }
            }
        }
        return clamp(request.getRemoteAddr());
    }

    private static String extractRightmostXffEntry(HttpServletRequest request) {
        List<String> headerValues = new ArrayList<>();
        Enumeration<String> headers = request.getHeaders("X-Forwarded-For");
        if (headers != null && headers.hasMoreElements()) {
            while (headers.hasMoreElements()) {
                String value = headers.nextElement();
                if (value != null) {
                    headerValues.add(value);
                }
            }
        } else {
            String single = request.getHeader("X-Forwarded-For");
            if (single != null) {
                headerValues.add(single);
            }
        }
        for (int h = headerValues.size() - 1; h >= 0; h--) {
            String header = headerValues.get(h);
            int end = header.length();
            while (end > 0) {
                int comma = header.lastIndexOf(',', end - 1);
                String token = trimOws(header.substring(comma + 1, end));
                if (!token.isEmpty()) {
                    return token;
                }
                end = comma;
            }
        }
        return null;
    }

    /**
     * Validates a single candidate as an IPv4 or IPv6 literal (no DNS lookup).
     * Strips optional RFC 7239 IPv6 brackets {@code [..]} and optional IPv6
     * {@code %zone} suffix. Returns {@code null} on any invalid syntax, control
     * characters, whitespace, or length overflow.
     */
    static String parseIpLiteral(String candidate) {
        if (candidate == null || candidate.isEmpty() || candidate.length() > MAX_RAW_CANDIDATE_LENGTH) {
            return null;
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.isWhitespace(c)) {
                return null;
            }
        }
        String normalized = candidate;
        boolean bracketed = false;
        if (normalized.startsWith("[") || normalized.endsWith("]")) {
            if (normalized.length() <= 2 || !normalized.startsWith("[") || !normalized.endsWith("]")) {
                return null;
            }
            normalized = normalized.substring(1, normalized.length() - 1);
            bracketed = true;
        }
        int pct = normalized.indexOf('%');
        if (pct >= 0) {
            String addrPart = normalized.substring(0, pct);
            String zonePart = normalized.substring(pct + 1);
            if (!addrPart.contains(":") || !isValidZoneId(zonePart)) {
                return null;
            }
            normalized = addrPart;
        }
        if (bracketed && !normalized.contains(":")) {
            return null;
        }
        if (normalized.length() > MAX_IP_LENGTH) {
            return null;
        }
        return InetAddresses.isInetAddress(normalized) ? normalized : null;
    }

    private static boolean isValidZoneId(String zone) {
        if (zone.isEmpty()) {
            return false;
        }
        for (int i = 0; i < zone.length(); i++) {
            char c = zone.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** Trims only HTTP optional whitespace (SP and HTAB) so CR/LF/control chars are rejected. */
    private static String trimOws(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == ' ' || s.charAt(start) == '\t')) {
            start++;
        }
        while (end > start && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
            end--;
        }
        return s.substring(start, end);
    }

    private static String clamp(String ip) {
        if (ip == null || ip.length() <= MAX_IP_LENGTH) {
            return ip;
        }
        return ip.substring(0, MAX_IP_LENGTH);
    }
}
