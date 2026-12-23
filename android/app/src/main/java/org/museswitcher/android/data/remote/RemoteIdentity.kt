package org.museswitcher.android.data.remote

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device identity + secret wrapping, backed by Android Keystore.
 *
 * - Identity: P-256 EC keypair generated inside Keystore (non-exportable,
 *   hardware-backed where the device supports it). Only the SPKI public
 *   key ever leaves the device; signing happens in Keystore.
 * - Wrap key: AES-256-GCM Keystore key encrypting the per-device relay
 *   token at rest in PersistedAppState. The token itself is never logged.
 */
object RemoteIdentity {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val IDENTITY_ALIAS = "musemux_remote_identity_v1"
    private const val WRAP_ALIAS = "musemux_remote_wrap_v1"

    data class Identity(
        val deviceId: String,
        /** SPKI DER, base64url — the `idPub` transmission string. */
        val idPub: String,
        val idPubDer: ByteArray,
        val publicKey: PublicKey,
        val privateKey: PrivateKey,
    )

    @Synchronized
    fun identity(): Identity {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(IDENTITY_ALIAS)) {
            val generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, KEYSTORE,
            )
            generator.initialize(
                KeyGenParameterSpec.Builder(
                    IDENTITY_ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
                )
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            generator.generateKeyPair()
        }
        val privateKey = keyStore.getKey(IDENTITY_ALIAS, null) as PrivateKey
        val publicKey = keyStore.getCertificate(IDENTITY_ALIAS).publicKey
        val der = publicKey.encoded
        return Identity(
            deviceId = RemoteCrypto.deviceIdFor(der),
            idPub = RemoteCrypto.b64UrlEncode(der),
            idPubDer = der,
            publicKey = publicKey,
            privateKey = privateKey,
        )
    }

    /** Human-readable device name sent in the pair hello (relay-visible). */
    fun deviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val name = when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() || model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return name.ifEmpty { "Android" }.take(64)
    }

    private fun wrapKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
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
    fun wrapSecret(plaintext: String): Pair<String, String> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return RemoteCrypto.b64Encode(iv) to RemoteCrypto.b64Encode(ct)
    }

    fun unwrapSecret(wrapIvB64: String, wrappedB64: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, wrapKey(),
            GCMParameterSpec(128, RemoteCrypto.b64Decode(wrapIvB64)),
        )
        String(cipher.doFinal(RemoteCrypto.b64Decode(wrappedB64)), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    /**
     * Erase pairing secrets (relay token wrap key). The identity keypair is
     * kept so re-pairing reuses the same deviceId; the Mac-side registration
     * is what grants access, and it is revoked there.
     */
    @Synchronized
    fun clearPairingSecrets() {
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(WRAP_ALIAS)) keyStore.deleteEntry(WRAP_ALIAS)
        }
    }
}
