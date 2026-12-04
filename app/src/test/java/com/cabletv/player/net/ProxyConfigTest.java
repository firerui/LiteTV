package com.cabletv.player.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.Arrays;

/** Parsing, masking and bypass rules of the proxy settings. Plain JVM, no Android. */
public class ProxyConfigTest {

    @Test
    public void empty_meansNoProxy() throws Exception {
        assertNull(ProxyConfig.parse(null));
        assertNull(ProxyConfig.parse(""));
        assertNull(ProxyConfig.parse("   "));
    }

    @Test
    public void socks5h_withCredentials() throws Exception {
        ProxyConfig config = ProxyConfig.parse(" socks5h://user:p%40ss%3Aword@Proxy.Example.com:1080/ ");
        assertEquals(ProxyConfig.Type.SOCKS5H, config.type);
        assertEquals("proxy.example.com", config.host);
        assertEquals(1080, config.port);
        assertEquals("user", config.username);
        assertEquals("p@ss:word", config.password);
        assertTrue(config.resolvesRemotely());
        assertEquals("socks5h://user:p%40ss%3Aword@proxy.example.com:1080", config.toUrl(false));
        assertEquals("socks5h://user:******@proxy.example.com:1080", config.toUrl(true));
    }

    @Test
    public void defaultPorts_andTypes() throws Exception {
        assertEquals(1080, ProxyConfig.parse("socks5://10.0.0.1").port);
        assertFalse(ProxyConfig.parse("socks5://10.0.0.1").resolvesRemotely());
        assertEquals(8080, ProxyConfig.parse("http://10.0.0.1").port);
        assertTrue(ProxyConfig.parse("HTTP://10.0.0.1:3128").resolvesRemotely());
    }

    @Test
    public void ipv6Host() throws Exception {
        ProxyConfig config = ProxyConfig.parse("socks5h://[::1]:9050");
        assertEquals("::1", config.host);
        assertEquals(9050, config.port);
        assertEquals("socks5h://[::1]:9050", config.toUrl(false));
    }

    @Test
    public void invalidValues_areRejectedWithAReason() {
        expect("127.0.0.1:1080", ProxyConfig.Error.MISSING_SCHEME);
        expect("https://proxy:443", ProxyConfig.Error.UNSUPPORTED_SCHEME);
        expect("socks4://proxy:1080", ProxyConfig.Error.UNSUPPORTED_SCHEME);
        expect("socks5h://:1080", ProxyConfig.Error.BAD_HOST);
        expect("socks5h://bad host:1080", ProxyConfig.Error.BAD_HOST);
        expect("socks5h://proxy:0", ProxyConfig.Error.BAD_PORT);
        expect("socks5h://proxy:70000", ProxyConfig.Error.BAD_PORT);
        expect("socks5h://proxy:abc", ProxyConfig.Error.BAD_PORT);
        expect("http://proxy:8080/path", ProxyConfig.Error.BAD_FORMAT);
        expect("http://:secret@proxy:8080", ProxyConfig.Error.BAD_FORMAT);
    }

    @Test
    public void maskedPassword_keepsStoredOne_onlyForTheSameProxyAndUser() throws Exception {
        String stored = "socks5h://alice:s3cret@proxy.example.com:1080";
        assertEquals(stored, ProxyConfig.resolveSubmitted(
                "socks5h://alice:******@proxy.example.com:1080", stored));
        // A new password replaces the old one.
        assertEquals("socks5h://alice:new@proxy.example.com:1080", ProxyConfig.resolveSubmitted(
                "socks5h://alice:new@proxy.example.com:1080", stored));
        // The mask aimed at another server must not carry the password over to it.
        try {
            ProxyConfig.resolveSubmitted("socks5h://alice:******@evil.example.com:1080", stored);
            fail("mask for a different host accepted");
        } catch (ProxyConfig.ParseException expected) {
            assertEquals(ProxyConfig.Error.BAD_FORMAT, expected.error);
        }
        assertEquals("", ProxyConfig.resolveSubmitted("", stored));
    }

    @Test
    public void bypass_loopbackAlways_lanWhenAsked_andUserPatterns() {
        ProxyBypass none = new ProxyBypass(false, null);
        assertTrue(none.shouldBypass("127.0.0.1"));
        assertTrue(none.shouldBypass("localhost"));
        assertTrue(none.shouldBypass("[::1]"));
        assertFalse(none.shouldBypass("192.168.1.10"));
        assertFalse(none.shouldBypass("example.com"));

        ProxyBypass lan = new ProxyBypass(true, null);
        assertTrue(lan.shouldBypass("192.168.1.10"));
        assertTrue(lan.shouldBypass("10.20.30.40"));
        assertTrue(lan.shouldBypass("172.20.0.1"));
        assertFalse(lan.shouldBypass("172.32.0.1"));
        assertTrue(lan.shouldBypass("router"));
        assertTrue(lan.shouldBypass("nas.local"));
        assertTrue(lan.shouldBypass("fd00::1"));
        assertFalse(lan.shouldBypass("8.8.8.8"));
        assertFalse(lan.shouldBypass("iptv.example.com"));

        ProxyBypass list = new ProxyBypass(false,
                ProxyBypass.parseList("*.cdn.example.com, iptv.example.org;100.64.0.0/10 | .tv"));
        assertEquals(Arrays.asList("*.cdn.example.com", "iptv.example.org", "100.64.0.0/10", ".tv"),
                ProxyBypass.parseList("*.cdn.example.com, iptv.example.org;100.64.0.0/10 | .tv"));
        assertTrue(list.shouldBypass("a.cdn.example.com"));
        assertTrue(list.shouldBypass("cdn.example.com"));
        assertFalse(list.shouldBypass("cdn.example.com.evil.net"));
        assertTrue(list.shouldBypass("IPTV.example.org"));
        assertTrue(list.shouldBypass("100.100.1.1"));
        assertFalse(list.shouldBypass("100.128.0.1"));
        assertTrue(list.shouldBypass("live.tv"));
        assertFalse(list.shouldBypass("example.org"));
    }

    private static void expect(String url, ProxyConfig.Error error) {
        try {
            ProxyConfig.parse(url);
            fail("accepted " + url);
        } catch (ProxyConfig.ParseException e) {
            assertEquals(url, error, e.error);
        }
    }
}
