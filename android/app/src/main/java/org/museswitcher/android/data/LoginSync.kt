package org.museswitcher.android.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.KeyStore
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 1.13.7 login-state sync (Mac -> this phone, LAN E2E only) and
 * Mac-initiated phone logout.
 *
 * Received cookies are re-validated here with the same whitelist the
 * Mac applies (muse.ai / meta.com only, auth-looking or HttpOnly,
 * no noise, not expired) so a compromised/misbehaving peer cannot
 * plant arbitrary-site cookies. At rest they are AES-256-GCM wrapped
 * under a dedicated non-exportable Android Keystore key (separate
 * from the pairing wrap key, so clearing pairing never orphans or
 * exposes them). Cookie values are never logged.
 */
object LoginSync {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val WRAP_ALIAS = "musemux_login_sync_wrap_v1"

    data class ReceivedAccount(
        val macAccountId: String,
        val alias: String,
        val email: String?,
        val cookies: List<CookieSpec>,
    )

    private val noiseExact = setOf(
        "_ga", "_gid", "_gat", "_fbp", "_fbc", "_ttclid", "_uetsid",
        "_uetvid", "_clck", "_clsk", "__cf_bm", "cf_clearance",
        "__cfduid", "_cfuvid", "__cflb", "ak_bmsc", "bm_sz", "bm_sv",
        "_abck", "aws-waf-token", "hubspotutk", "_rdt_uuid",
        "_pin_unauth", "muc_ads", "locale", "lang", "theme",
        "color_scheme", "tz", "timezone", "dpr", "wd", "viewport",
        "datr", "sb", "fr", "oai-did", "device_id", "did",
        "client_id", "guest_id", "anon_id",
    )
    private val noisePrefixes = listOf(
        "_ga_", "_gid_", "_gat_", "_gcl_", "_hj", "_pk_", "_ym_",
        "_dd_s", "ajs_", "amplitude_", "mp_", "ph_", "intercom-",
        "__hs", "__cf", "cf_", "incap_ses_", "visid_incap_",
    )
    private val noiseSubstrings = listOf(
        "csrf", "xsrf", "analytics", "telemetry", "sentry",
        "datadog", "intercom",
    )
    private val authKeywords = listOf(
        "session", "sess", "token", "auth", "jwt", "refresh",
        "oauth", "oidc", "sso", "login", "credential", "bearer",
    )

    fun isNoiseName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return true
        if (lower in noiseExact) return true
        if (noisePrefixes.any { lower.startsWith(it) }) return true
        return noiseSubstrings.any { lower.contains(it) }
    }

    fun isAuthName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (authKeywords.any { lower.contains(it) }) return true
        return lower == "sid" || lower == "c_user" || lower == "xs" ||
            lower.endsWith(".sid") || lower.endsWith("_sid") ||
            lower.endsWith("-sid") || lower.startsWith("__secure-") ||
            lower.startsWith("__host-")
    }

    /** Same whitelist as the Mac filter (defense in depth). */
    fun isLoginSyncCookie(
        spec: CookieSpec,
        nowSec: Double = System.currentTimeMillis() / 1000.0,
    ): Boolean {
        val domain = spec.domain.trim().trimStart('.').lowercase(Locale.ROOT)
        val domainOk = domain == "muse.ai" || domain.endsWith(".muse.ai") ||
            domain == "meta.com" || domain.endsWith(".meta.com")
        if (!domainOk) return false
        val name = spec.name.trim()
        if (name.isEmpty() || name.length > 128) return false
        if (name.any { it == ';' || it == '=' || it == ' ' || it == '\n' || it == '\r' }) {
            return false
        }
        if (spec.value.isEmpty() || spec.value.length > 8192) return false
        if (spec.value.any { it == ';' || it == '\n' || it == '\r' }) return false
        val exp = spec.expirationDate
        if (exp != null && spec.session != true && exp <= nowSec) return false
        if (isNoiseName(name)) return false
        return isAuthName(name) || spec.httpOnly
    }

    fun filterCookies(cookies: List<CookieSpec>): List<CookieSpec> {
        val seen = HashSet<String>()
        val out = mutableListOf<CookieSpec>()
        for (c in cookies) {
            if (!isLoginSyncCookie(c)) continue
            val key = "${c.domain.lowercase(Locale.ROOT)}|${c.path}|${c.name}"
            if (seen.add(key)) out.add(c)
            if (out.size >= 64) break
        }
        return out
    }

    /** Parse the Mac pull response; throws with a user-facing message. */
    fun parsePullResponse(data: JsonObject): List<ReceivedAccount> {
        val arr = data["accounts"] as? JsonArray
            ?: throw IllegalStateException("Mac 返回的登录态数据不完整，请在 Mac 重新发起同步")
        val out = mutableListOf<ReceivedAccount>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val macId = obj["accountId"]?.jsonPrimitive?.contentOrNull
                ?.trim().orEmpty()
            val alias = obj["alias"]?.jsonPrimitive?.contentOrNull
                ?.trim().orEmpty()
            if (macId.isEmpty() || alias.isEmpty()) continue
            val email = obj["email"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.ifEmpty { null }
            val rawCookies = (obj["cookies"] as? JsonArray)?.mapNotNull { cEl ->
                val c = cEl as? JsonObject ?: return@mapNotNull null
                val name = c["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val value = c["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (name.isEmpty() || value.isEmpty()) return@mapNotNull null
                CookieSpec(
                    name = name,
                    value = value,
                    domain = c["domain"]?.jsonPrimitive?.contentOrNull
                        ?.trim().orEmpty().ifEmpty { ".muse.ai" },
                    path = c["path"]?.jsonPrimitive?.contentOrNull
                        ?.ifEmpty { "/" } ?: "/",
                    secure = c["secure"]?.jsonPrimitive?.booleanOrNull ?: true,
                    httpOnly = c["httpOnly"]?.jsonPrimitive?.booleanOrNull ?: false,
                    sameSite = c["sameSite"]?.jsonPrimitive?.contentOrNull,
                    expirationDate = c["expirationDate"]?.jsonPrimitive?.doubleOrNull,
                    hostOnly = c["hostOnly"]?.jsonPrimitive?.booleanOrNull,
                    session = c["session"]?.jsonPrimitive?.booleanOrNull,
                )
            }.orEmpty()
            val cookies = filterCookies(rawCookies)
            if (cookies.isNotEmpty()) {
                out.add(ReceivedAccount(macId, alias, email, cookies))
            }
        }
        if (out.isEmpty()) {
            throw IllegalStateException(
                "同步到的登录态已失效或不完整，请在 Mac 重新勾选同步，或在本机手动登录",
            )
        }
        return out
    }

    /**
     * Match a received account to a local one: same id (synced before
     * via backup/WebDAV), else exact email, else null (caller creates
     * a local account reusing the Mac id so future syncs/logout match).
     */
    fun matchLocalAccount(
        received: ReceivedAccount,
        accounts: List<AccountRecord>,
    ): AccountRecord? {
        accounts.firstOrNull { it.id == received.macAccountId }?.let { return it }
        val email = received.email?.lowercase(Locale.ROOT) ?: return null
        return accounts.firstOrNull {
            it.email?.lowercase(Locale.ROOT) == email
        }
    }

    // ---- Keystore wrap (dedicated alias) --------------------------------

    private fun wrapKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE,
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /** Returns (iv, ciphertext||tag), both standard base64. */
    fun wrapCookies(cookies: List<CookieSpec>): Pair<String, String> {
        val json = MuseJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(CookieSpec.serializer()),
            cookies,
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv) to
            Base64.getEncoder().encodeToString(ct)
    }

    fun unwrapCookies(wrapIvB64: String, wrappedB64: String): List<CookieSpec>? =
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, wrapKey(),
                GCMParameterSpec(128, Base64.getDecoder().decode(wrapIvB64)),
            )
            val json = String(
                cipher.doFinal(Base64.getDecoder().decode(wrappedB64)),
                Charsets.UTF_8,
            )
            MuseJson.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(CookieSpec.serializer()),
                json,
            )
        } catch (_: Exception) {
            null
        }
}
