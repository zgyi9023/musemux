package org.museswitcher.android.data

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 100% wire-compatible AES-256-GCM + PBKDF2-HMAC-SHA256 implementation for
 * `.musebackup` files shared across macOS (Swift CryptoKit), Windows (Rust aes-gcm),
 * and Android (javax.crypto).
 */
object BackupCrypto {
    const val BACKUP_FORMAT = "muse-switcher-backup-v1"
    const val PBKDF2_ITERATIONS = 150_000
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 1_000_000

    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val TAG_LEN = 16
    private const val KEY_BITS = 256

    private val secureRandom = SecureRandom()

    fun encryptPayload(payload: BackupPayload, passphrase: String): BackupEnvelope {
        val cleanPass = passphrase.trim()
        require(cleanPass.length >= 4) { "加密口令至少需要 4 位字符" }

        val plainBytes = MuseJson.encodeToString(BackupPayload.serializer(), payload)
            .toByteArray(Charsets.UTF_8)

        val salt = ByteArray(SALT_LEN).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { secureRandom.nextBytes(it) }

        val keyBytes = deriveKey(cleanPass, salt, PBKDF2_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_LEN * 8, iv))
        val sealed = cipher.doFinal(plainBytes)
        require(sealed.size >= TAG_LEN) { "密文异常" }

        val ct = sealed.copyOfRange(0, sealed.size - TAG_LEN)
        val tag = sealed.copyOfRange(sealed.size - TAG_LEN, sealed.size)

        val enc = Base64.getEncoder()
        val cookieAccCount = payload.accountCookies.values.count { it.isNotEmpty() }

        return BackupEnvelope(
            format = BACKUP_FORMAT,
            version = 1,
            kdf = "pbkdf2-sha256",
            iterations = PBKDF2_ITERATIONS,
            cipher = "AES-256-GCM",
            salt = enc.encodeToString(salt),
            iv = enc.encodeToString(iv),
            tag = enc.encodeToString(tag),
            ciphertext = enc.encodeToString(ct),
            exportedAtMs = if (payload.exportedAtMs > 0L) payload.exportedAtMs else System.currentTimeMillis(),
            summary = BackupSummary(
                accountCount = payload.accounts.size,
                cookieAccountCount = cookieAccCount,
                groupCount = payload.groupChats.size,
                skillCount = payload.skills.size,
                pluginCount = payload.plugins.size,
            ),
        )
    }

    fun encryptToJson(payload: BackupPayload, passphrase: String): String {
        val env = encryptPayload(payload, passphrase)
        return MuseJson.encodeToString(BackupEnvelope.serializer(), env)
    }

    fun decryptEnvelopeBytes(raw: ByteArray, passphrase: String): BackupPayload {
        val cleanPass = passphrase.trim()
        require(cleanPass.length >= 4) { "请输入至少 4 位解密口令" }

        val stripped = if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            raw.copyOfRange(3, raw.size)
        } else {
            raw
        }

        val env = try {
            MuseJson.decodeFromString(BackupEnvelope.serializer(), stripped.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("备份文件格式无效", e)
        }

        require(env.format == BACKUP_FORMAT) { "不支持的备份文件格式：${env.format}" }
        require(env.iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "备份加密迭代次数超出安全允许范围（10,000 ~ 1,000,000）"
        }

        val dec = Base64.getDecoder()
        val salt = dec.decode(env.salt)
        val iv = dec.decode(env.iv)
        val tag = dec.decode(env.tag)
        val ct = dec.decode(env.ciphertext)
        require(iv.size == IV_LEN && tag.size == TAG_LEN) { "备份加密头无效" }

        val combined = ByteArray(ct.size + tag.size)
        System.arraycopy(ct, 0, combined, 0, ct.size)
        System.arraycopy(tag, 0, combined, ct.size, tag.size)

        val plainBytes = tryDecrypt(cleanPass, salt, env.iterations, iv, combined)
            ?: if (cleanPass != passphrase) {
                tryDecrypt(passphrase, salt, env.iterations, iv, combined)
            } else {
                null
            }
            ?: throw IllegalArgumentException("口令错误或备份文件已损坏")

        return try {
            MuseJson.decodeFromString(BackupPayload.serializer(), plainBytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("解密后内容解析失败：${e.message}", e)
        }
    }

    private fun tryDecrypt(
        password: String,
        salt: ByteArray,
        iterations: Int,
        iv: ByteArray,
        combinedCipherAndTag: ByteArray,
    ): ByteArray? {
        return try {
            val keyBytes = deriveKey(password, salt, iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_LEN * 8, iv))
            cipher.doFinal(combinedCipherAndTag)
        } catch (_: Exception) {
            null
        }
    }

    // ---- Generic envelope (milestone C sync reuses the backup envelope
    // shape with format=muse-switcher-sync-v2, PBKDF2 600k, passphrase
    // >= 12 enforced by the sync layer; old backups keep their own
    // iterations from the envelope header). ----

    fun newSalt(): ByteArray = ByteArray(SALT_LEN).also { secureRandom.nextBytes(it) }

    fun deriveKeyBytes(password: String, salt: ByteArray, iterations: Int): ByteArray =
        deriveKey(password, salt, iterations)

    /** Encrypt with a pre-derived key (one PBKDF2 per sync session). */
    fun encryptWithKey(plain: ByteArray, keyBytes: ByteArray, salt: ByteArray, iterations: Int, format: String): String {
        val iv = ByteArray(IV_LEN).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_LEN * 8, iv))
        val sealed = cipher.doFinal(plain)
        val enc = Base64.getEncoder()
        val env = BackupEnvelope(
            format = format, version = 2, kdf = "pbkdf2-sha256", iterations = iterations,
            cipher = "AES-256-GCM", salt = enc.encodeToString(salt), iv = enc.encodeToString(iv),
            tag = enc.encodeToString(sealed.copyOfRange(sealed.size - TAG_LEN, sealed.size)),
            ciphertext = enc.encodeToString(sealed.copyOfRange(0, sealed.size - TAG_LEN)),
            exportedAtMs = System.currentTimeMillis(), summary = BackupSummary(),
        )
        return MuseJson.encodeToString(BackupEnvelope.serializer(), env)
    }

    fun parseEnvelopeHeader(raw: ByteArray): BackupEnvelope {
        val stripped = if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            raw.copyOfRange(3, raw.size)
        } else raw
        return try {
            MuseJson.decodeFromString(BackupEnvelope.serializer(), stripped.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("同步文件格式无效", e)
        }
    }

    /** Decrypt an envelope with a pre-derived key; throws on wrong key. */
    fun decryptWithKey(env: BackupEnvelope, keyBytes: ByteArray): ByteArray {
        val dec = Base64.getDecoder()
        val iv = dec.decode(env.iv); val tag = dec.decode(env.tag); val ct = dec.decode(env.ciphertext)
        require(iv.size == IV_LEN && tag.size == TAG_LEN) { "同步文件加密头无效" }
        val combined = ct + tag
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(TAG_LEN * 8, iv))
            cipher.doFinal(combined)
        } catch (e: Exception) {
            throw IllegalArgumentException("口令错误或同步文件已损坏（本地数据未改动）", e)
        }
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
