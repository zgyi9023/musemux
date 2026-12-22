package org.museswitcher.android.data

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Snapshot encryption: PBKDF2-HMAC-SHA256 [SYNC_PBKDF2_ITERATIONS] (600k,
 * same as incremental sync) derives an AES-256-GCM key from the
 * sync/backup passphrase with a fresh per-record salt ([MemoryBackupRecord.kdfSalt],
 * base64). [MemoryBackupRecord.encryptedSnapshot] is base64(iv || ciphertext || tag)
 * with a fresh 12-byte IV per record. Same passphrase on Mac and Android
 * restores either side's backups; the passphrase itself is memory-only
 * and never persisted or logged.
 */
object MemoryBackupCrypto {
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val TAG_LEN = 16
    private val secureRandom = SecureRandom()

    /** Encrypt a verified, redacted snapshot into a persistable record. */
    fun encryptSnapshot(
        id: String,
        accountId: String,
        accountAlias: String,
        deviceId: String,
        createdAtMs: Long,
        snapshotText: String,
        passphrase: String,
    ): MemoryBackupRecord {
        SyncEngine.requireSyncPassphrase(passphrase)
        val parsed = MemorySnapshot.parse(snapshotText)
        val salt = ByteArray(SALT_LEN).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { secureRandom.nextBytes(it) }
        val key = BackupCrypto.deriveKeyBytes(
            passphrase.trim(), salt, SYNC_PBKDF2_ITERATIONS,
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_LEN * 8, iv),
        )
        val plain = snapshotText.toByteArray(Charsets.UTF_8)
        val sealed = cipher.doFinal(plain)
        val enc = Base64.getEncoder()
        return MemoryBackupRecord(
            id = id,
            accountId = accountId,
            accountAlias = accountAlias,
            createdAtMs = createdAtMs,
            deviceId = deviceId,
            sectionCount = parsed.sectionCount,
            sizeBytes = plain.size.toLong(),
            sha256 = parsed.sha256,
            encryptedSnapshot = enc.encodeToString(iv + sealed),
            kdfSalt = enc.encodeToString(salt),
            formatVersion = MEMORY_BACKUP_FORMAT_VERSION,
        )
    }

    /**
     * Decrypt + integrity-check a record. Throws IllegalArgumentException
     * on wrong passphrase / corruption / hash mismatch; messages never
     * contain snapshot content.
     */
    fun decryptSnapshot(record: MemoryBackupRecord, passphrase: String): String {
        SyncEngine.requireSyncPassphrase(passphrase)
        require(record.formatVersion == MEMORY_BACKUP_FORMAT_VERSION) {
            "不支持的记忆备份格式版本：${record.formatVersion}"
        }
        val dec = Base64.getDecoder()
        val salt = runCatching { dec.decode(record.kdfSalt) }.getOrNull()
            ?: throw IllegalArgumentException("记忆备份损坏（salt 无效）")
        val packed = runCatching { dec.decode(record.encryptedSnapshot) }.getOrNull()
            ?: throw IllegalArgumentException("记忆备份损坏（密文无效）")
        require(packed.size > IV_LEN + TAG_LEN) { "记忆备份损坏（密文过短）" }
        val iv = packed.copyOfRange(0, IV_LEN)
        val sealed = packed.copyOfRange(IV_LEN, packed.size)
        val key = BackupCrypto.deriveKeyBytes(
            passphrase.trim(), salt, SYNC_PBKDF2_ITERATIONS,
        )
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_LEN * 8, iv),
            )
            cipher.doFinal(sealed)
        } catch (e: Exception) {
            throw IllegalArgumentException("口令错误或记忆备份已损坏", e)
        }
        val text = plain.toString(Charsets.UTF_8)
        val parsed = MemorySnapshot.parse(text)
        require(parsed.sha256 == record.sha256) { "记忆备份哈希与记录不一致" }
        return text
    }
}
