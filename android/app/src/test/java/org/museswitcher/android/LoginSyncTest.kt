package org.museswitcher.android

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.CookieSpec
import org.museswitcher.android.data.LoginSync
import org.museswitcher.android.data.remote.RemoteCrypto

/** 1.13.7 login-sync whitelist / payload / matching / sign texts. */
class LoginSyncTest {
    private val future = System.currentTimeMillis() / 1000.0 + 86_400

    private fun spec(
        name: String,
        domain: String = "muse.ai",
        httpOnly: Boolean = false,
        exp: Double? = future,
        value: String = "FAKE",
    ) = CookieSpec(
        name = name, value = value, domain = domain, path = "/",
        secure = true, httpOnly = httpOnly, sameSite = "lax",
        expirationDate = exp, hostOnly = !domain.startsWith("."),
        session = exp == null,
    )

    @Test
    fun whitelistKeepsOnlyAuthMuseMetaCookies() {
        val kept = LoginSync.filterCookies(
            listOf(
                spec("__Secure-muse-session", httpOnly = true),
                spec("c_user", domain = ".meta.com"),
                spec("xs", domain = ".meta.com", httpOnly = true),
                spec("auth.meta.com-session", domain = "auth.meta.com"),
                spec("_ga", domain = ".muse.ai"),
                spec("theme", domain = ".muse.ai"),
                spec("datr", domain = ".meta.com"),
                spec("c_user", domain = ".facebook.com"),
                spec("session", domain = "muse.ai.evil.com"),
                spec("__Secure-old", httpOnly = true, exp = 1.0),
                spec("bad;name", httpOnly = true),
                spec("session", value = "a;b"),
            ),
        )
        assertEquals(
            listOf("__Secure-muse-session", "c_user", "xs", "auth.meta.com-session"),
            kept.map { it.name },
        )
    }

    @Test
    fun parsePullResponseFiltersAndRejectsEmpty() {
        val data = buildJsonObject {
            putJsonArray("accounts") {
                add(buildJsonObject {
                    put("accountId", "acc-a")
                    put("alias", "甲")
                    put("email", "a@example.com")
                    putJsonArray("cookies") {
                        add(buildJsonObject {
                            put("name", "__Secure-muse-session")
                            put("value", "FAKE")
                            put("domain", "muse.ai")
                            put("httpOnly", true)
                            put("expirationDate", future)
                        })
                        add(buildJsonObject {
                            put("name", "_ga")
                            put("value", "FAKE")
                            put("domain", ".muse.ai")
                        })
                    }
                })
                add(buildJsonObject {
                    put("accountId", "acc-b")
                    put("alias", "乙")
                    putJsonArray("cookies") {
                        add(buildJsonObject {
                            put("name", "theme")
                            put("value", "dark")
                            put("domain", ".muse.ai")
                        })
                    }
                })
            }
        }
        val received = LoginSync.parsePullResponse(data)
        assertEquals(1, received.size)
        assertEquals("acc-a", received[0].macAccountId)
        assertEquals(1, received[0].cookies.size)

        try {
            LoginSync.parsePullResponse(buildJsonObject {
                putJsonArray("accounts") {}
            })
            fail("empty payload must throw")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("失效"))
        }
    }

    @Test
    fun matchByIdThenEmailElseNull() {
        val accounts = listOf(
            AccountRecord(id = "acc-a", alias = "甲", email = "a@example.com"),
            AccountRecord(id = "local-1", alias = "本地", email = "b@example.com"),
        )
        val byId = LoginSync.ReceivedAccount("acc-a", "甲", null, emptyList())
        assertEquals("acc-a", LoginSync.matchLocalAccount(byId, accounts)?.id)
        val byEmail = LoginSync.ReceivedAccount(
            "mac-x", "乙", "B@example.com", emptyList(),
        )
        assertEquals("local-1", LoginSync.matchLocalAccount(byEmail, accounts)?.id)
        val none = LoginSync.ReceivedAccount("mac-y", "丙", null, emptyList())
        assertNull(LoginSync.matchLocalAccount(none, accounts))
    }

    @Test
    fun signTextsAreDomainSeparated() {
        val pull = RemoteCrypto.loginSyncPullSignText("dev", "nonce", 1L)
        val logout = RemoteCrypto.loginSyncLogoutSignText("dev", "cmd", "acc", 2L)
        val ack = RemoteCrypto.loginSyncLogoutAckSignText(
            "dev", "cmd", "acc", "nonce", 3L,
        )
        assertTrue(pull.startsWith("musemux-remote/v2/login-sync-pull\n"))
        assertTrue(logout.startsWith("musemux-remote/v2/login-sync-logout\n"))
        assertTrue(ack.startsWith("musemux-remote/v2/login-sync-logout-ack\n"))
        assertFalse(pull == logout)
        assertFalse(logout == ack)
    }
}
