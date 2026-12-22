package org.museswitcher.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.museswitcher.android.data.WebDavConfig
import org.museswitcher.android.data.WebDavSync
import java.net.InetSocketAddress
import java.net.Socket

/**
 * On-device cleartext regression: a plain-HTTP WebDAV server on the
 * emulator host (10.0.2.2, a private address) must be reachable through
 * the app's OkHttp stack — this is what LAN/Tailscale NAS sync relies on.
 * Skipped when no local test server is listening on port 18085.
 */
@RunWith(AndroidJUnit4::class)
class WebDavCleartextInstrumentedTest {

    @Test
    fun privateHttpWebDavRoundTrip() = runBlocking {
        val reachable = try {
            Socket().use { it.connect(InetSocketAddress("10.0.2.2", 18085), 3000) }
            true
        } catch (_: Exception) {
            false
        }
        assumeTrue("local WebDAV test server not running", reachable)

        val cfg = WebDavConfig(
            url = "http://10.0.2.2:18085/muse-switcher/",
            username = "test",
            password = "test",
        )
        val status = WebDavSync.testConnection(cfg)
        assertTrue(status.contains("WebDAV 连接正常"))

        WebDavSync.syncMkcol(cfg, "muse-switcher-sync-v2")
        val payload = """{"probe":"cleartext-196"}""".toByteArray(Charsets.UTF_8)
        WebDavSync.syncPut(cfg, "muse-switcher-sync-v2/probe.json", payload)
        val fetched = WebDavSync.syncGet(cfg, "muse-switcher-sync-v2/probe.json")
        assertEquals(String(payload, Charsets.UTF_8), String(fetched!!, Charsets.UTF_8))
    }
}
