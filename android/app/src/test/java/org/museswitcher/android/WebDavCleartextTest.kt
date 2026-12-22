package org.museswitcher.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.museswitcher.android.data.WebDavConfig
import org.museswitcher.android.data.WebDavSync

/**
 * Cleartext policy: platform config permits cleartext (CIDR ranges cannot
 * be expressed in networkSecurityConfig), so code must allow http only to
 * loopback/private/CGNAT/.local hosts and refuse public http explicitly.
 */
class WebDavCleartextTest {

    private fun cfg(url: String) = WebDavConfig(url = url)

    @Test
    fun privateHttpWebDavUrlsAreAllowed() {
        val allowed = listOf(
            "http://192.168.1.10:5005/muse-switcher/", // LAN NAS
            "http://100.64.1.10:5005/muse-switcher/",  // Tailscale CGNAT
            "http://10.0.0.5:5005/dav/",
            "http://172.16.0.5:5005/dav/",
            "http://172.31.255.254:5005/dav/",
            "http://127.0.0.1:5005/dav/",
            "http://localhost:5005/dav/",
            "http://nas.local:5005/dav/",
        )
        for (url in allowed) {
            val resolved = WebDavSync.resolveSyncUrl(cfg(url), "muse-switcher-sync-v2/manifest.json")
            assertEquals("http", resolved.scheme)
            WebDavSync.resolveRemoteUrl(cfg(url))
        }
    }

    @Test
    fun publicHttpsWebDavUrlsAreAllowed() {
        val resolved = WebDavSync.resolveSyncUrl(
            cfg("https://dav.example.com/muse-switcher/"),
            "muse-switcher-sync-v2/manifest.json",
        )
        assertEquals("https", resolved.scheme)
        WebDavSync.resolveRemoteUrl(cfg("https://203.0.113.10:5006/muse-switcher/"))
    }

    @Test
    fun publicHttpWebDavUrlsAreRejected() {
        val rejected = listOf(
            "http://203.0.113.10:5005/muse-switcher/", // public IP
            "http://8.8.8.8/dav/",
            "http://dav.example.com/muse-switcher/",    // public hostname
            "http://172.32.0.5:5005/dav/",             // just outside 172.16/12
            "http://100.128.0.5:5005/dav/",            // just outside 100.64/10
            "http://192.169.1.5:5005/dav/",            // not 192.168/16
            "http://11.0.0.5:5005/dav/",               // not 10/8
        )
        for (url in rejected) {
            try {
                WebDavSync.resolveSyncUrl(cfg(url), "muse-switcher-sync-v2/manifest.json")
                fail("public http should be rejected: $url")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("公网 HTTP 已拒绝"))
            }
            try {
                WebDavSync.resolveRemoteUrl(cfg(url))
                fail("public http should be rejected: $url")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("公网 HTTP 已拒绝"))
            }
        }
    }

    @Test
    fun hostClassifierMatchesPrivateRanges() {
        assertTrue(WebDavSync.isLocalOrLanHost("192.168.1.10"))
        assertTrue(WebDavSync.isLocalOrLanHost("100.64.1.10"))
        assertTrue(WebDavSync.isLocalOrLanHost("100.64.0.1"))
        assertTrue(WebDavSync.isLocalOrLanHost("100.127.255.254"))
        assertTrue(WebDavSync.isLocalOrLanHost("localhost"))
        assertTrue(WebDavSync.isLocalOrLanHost("::1"))
        assertTrue(WebDavSync.isLocalOrLanHost("nas.local"))
        assertFalse(WebDavSync.isLocalOrLanHost("100.128.0.1"))
        assertFalse(WebDavSync.isLocalOrLanHost("172.32.0.1"))
        assertFalse(WebDavSync.isLocalOrLanHost("example.com"))
        assertFalse(WebDavSync.isLocalOrLanHost("192.168.1.10"))
        assertFalse(WebDavSync.isLocalOrLanHost(""))
    }
}
