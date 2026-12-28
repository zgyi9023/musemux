package org.museswitcher.android.data.remote

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Bound-device remote protocol cryptography (docs/remote-relay.md §6).
 *
 * Pure JVM (no Android imports) so the §6.6 test vector and the handshake
 * math run in unit tests. The phone never sees the room symmetric key:
 * identity is a P-256 keypair (private half in Android Keystore, see
 * [RemoteIdentity]), every connection derives fresh session keys from an
 * ephemeral ECDH exchange, and frames are AES-256-GCM with a seq-derived
 * nonce plus AAD binding room/from/to/id.
 */
object RemoteCrypto {
    const val PROTOCOL_PREFIX = "musemux-remote/v2"

    private val secureRandom = SecureRandom()

    // ---- base64 helpers -------------------------------------------------
    // Handshake fields: base64url without padding (§6.1).
    // e2ee2 iv/ct: standard base64 with padding (§6.5, same as legacy v1).

    fun b64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun b64UrlDecode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun b64Decode(text: String): ByteArray = Base64.getDecoder().decode(text)

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { secureRandom.nextBytes(it) }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String =
        sha256(bytes).joinToString("") { "%02x".format(it) }

    // ---- identity / device ids (§6.1) ------------------------------------

    /** deviceId = base64url(SHA256(idPub SPKI DER)[0..16)) — 22 chars. */
    fun deviceIdFor(idPubSpkiDer: ByteArray): String =
        b64UrlEncode(sha256(idPubSpkiDer).copyOfRange(0, 16))

    /** hfp = first 16 hex chars of SHA256(host identity SPKI DER). */
    fun hostFingerprint(hostIdPubSpkiDer: ByteArray): String =
        sha256Hex(hostIdPubSpkiDer).substring(0, 16)

    fun publicKeyFromSpki(spkiDer: ByteArray): ECPublicKey =
        KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(spkiDer)) as ECPublicKey

    // ---- ephemeral P-256 keys (§6.1) --------------------------------------

    fun generateEphemeralKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        }.generateKeyPair()

    /** Uncompressed point X9.63: 0x04 || X(32) || Y(32). */
    fun ephPubX963(publicKey: PublicKey): ByteArray {
        val point = (publicKey as ECPublicKey).w
        val out = ByteArray(65)
        out[0] = 0x04
        copyFixed(point.affineX, out, 1)
        copyFixed(point.affineY, out, 33)
        return out
    }

    fun ephPubFromX963(bytes: ByteArray): ECPublicKey {
        require(bytes.size == 65 && bytes[0] == 0x04.toByte()) { "bad ephPub" }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val params = ecParameterSpec()
        // Reject points off the curve / out of range before ECDH.
        val p = (params.curve.field as java.security.spec.ECFieldFp).p
        require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p) { "ephPub out of range" }
        val lhs = y.modPow(BigInteger.TWO, p)
        val rhs = x.modPow(BigInteger.valueOf(3), p)
            .add(params.curve.a.multiply(x)).add(params.curve.b).mod(p)
        require(lhs == rhs) { "ephPub not on curve" }
        return KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
    }

    private fun ecParameterSpec(): ECParameterSpec {
        val params = java.security.AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        return params.getParameterSpec(ECParameterSpec::class.java)
    }

    private fun copyFixed(value: BigInteger, out: ByteArray, offset: Int) {
        val raw = value.toByteArray()
        val src = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        System.arraycopy(src, 0, out, offset + (32 - src.size), src.size)
    }

    /**
     * ECDH shared secret = X coordinate, left-padded to 32 bytes (§6.2).
     * Some providers strip leading zero bytes; normalize both ways.
     */
    fun ecdhShared(privateKey: PrivateKey, peerPublic: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublic, true)
        val secret = agreement.generateSecret()
        return when {
            secret.size == 32 -> secret
            secret.size < 32 -> ByteArray(32 - secret.size) + secret
            else -> secret.copyOfRange(secret.size - 32, secret.size)
        }
    }

    // ---- HKDF-SHA256 (RFC 5869, hand-written; §6.2) ------------------------

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - written)
            System.arraycopy(previous, 0, out, written, take)
            written += take
            counter++
        }
        return out
    }

    // ---- transcript / session keys / SAS (§6.2, §6.4) ----------------------

    /**
     * All components are the exact transmission strings, joined with "\n",
     * no trailing newline. Order is fixed by the design doc; both ends must
     * build the identical string or key derivation and SAS diverge.
     */
    fun transcript(
        roomId: String,
        deviceId: String,
        hostDeviceId: String,
        idPub: String,
        hostIdPub: String,
        ephPubC: String,
        ephPubH: String,
        nonceC: String,
        nonceH: String,
    ): String = listOf(
        PROTOCOL_PREFIX, roomId, deviceId, hostDeviceId,
        idPub, hostIdPub, ephPubC, ephPubH, nonceC, nonceH,
    ).joinToString("\n")

    class SessionKeys(val c2h: ByteArray, val h2c: ByteArray)

    fun deriveSessionKeys(sharedSecret: ByteArray, transcript: String): SessionKeys {
        val salt = sha256(transcript.toByteArray(Charsets.UTF_8))
        return SessionKeys(
            c2h = hkdfSha256(
                sharedSecret, salt,
                "$PROTOCOL_PREFIX/c2h".toByteArray(Charsets.UTF_8), 32,
            ),
            h2c = hkdfSha256(
                sharedSecret, salt,
                "$PROTOCOL_PREFIX/h2c".toByteArray(Charsets.UTF_8), 32,
            ),
        )
    }

    /** 6-digit SAS both ends display for the user to compare (§6.4). */
    fun sasCode(transcript: String): String {
        val digest = sha256("$PROTOCOL_PREFIX/sas\n$transcript".toByteArray(Charsets.UTF_8))
        val value = ((digest[0].toLong() and 0xFF) shl 24) or
            ((digest[1].toLong() and 0xFF) shl 16) or
            ((digest[2].toLong() and 0xFF) shl 8) or
            (digest[3].toLong() and 0xFF)
        return "%06d".format(value % 1_000_000L)
    }

    // ---- handshake signatures & pairing proof (§6.3) ------------------------

    fun helloSignText(
        roomId: String, deviceId: String, idPub: String,
        ephPub: String, nonceC: String, ts: Long,
    ): String = "$PROTOCOL_PREFIX/hello\n$roomId\n$deviceId\n$idPub\n$ephPub\n$nonceC\n$ts"

    fun welcomeSignText(
        roomId: String, hostDeviceId: String, hostIdPub: String,
        ephPub: String, nonceH: String, ts: Long,
    ): String =
        "$PROTOCOL_PREFIX/welcome\n$roomId\n$hostDeviceId\n$hostIdPub\n$ephPub\n$nonceH\n$ts"

    /** 1.13.7 login-sync pull (LAN E2E only), signed fresh nonce. */
    fun loginSyncPullSignText(deviceId: String, nonce: String, ts: Long): String =
        "$PROTOCOL_PREFIX/login-sync-pull\n$deviceId\n$nonce\n$ts"

    /** 1.13.7 Mac phone-logout command (host-signed, no cookie). */
    fun loginSyncLogoutSignText(
        deviceId: String, commandId: String, accountId: String,
        requestedAtMs: Long,
    ): String =
        "$PROTOCOL_PREFIX/login-sync-logout\n$deviceId\n$commandId\n$accountId\n$requestedAtMs"

    /** 1.13.7 ack after executing a phone-logout command. */
    fun loginSyncLogoutAckSignText(
        deviceId: String, commandId: String, accountId: String,
        nonce: String, ts: Long,
    ): String =
        "$PROTOCOL_PREFIX/login-sync-logout-ack\n$deviceId\n$commandId\n$accountId\n$nonce\n$ts"

    /** ECDSA-P256-SHA256, ASN.1 DER output (matches CryptoKit derRepresentation). */
    fun sign(privateKey: PrivateKey, text: String): ByteArray =
        Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey)
            update(text.toByteArray(Charsets.UTF_8))
        }.sign()

    fun verify(publicKey: PublicKey, text: String, signatureDer: ByteArray): Boolean = try {
        Signature.getInstance("SHA256withECDSA").apply {
            initVerify(publicKey)
            update(text.toByteArray(Charsets.UTF_8))
        }.verify(signatureDer)
    } catch (_: Exception) {
        false
    }

    /** ptMac = base64url(HMAC-SHA256(ptBytes, "…/pt\n{room}\n{device}\n{eph}\n{nonce}")). */
    fun pairTokenMac(
        pairTokenBytes: ByteArray, roomId: String, deviceId: String,
        ephPub: String, nonceC: String,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairTokenBytes, "HmacSHA256"))
        val msg = "$PROTOCOL_PREFIX/pt\n$roomId\n$deviceId\n$ephPub\n$nonceC"
        return b64UrlEncode(mac.doFinal(msg.toByteArray(Charsets.UTF_8)))
    }

    // ---- e2ee2 frames (§6.5) -------------------------------------------------

    /** iv = 4 zero bytes || uint64BE(seq). */
    fun frameIv(seq: Long): ByteArray {
        val iv = ByteArray(12)
        var value = seq
        for (i in 11 downTo 4) {
            iv[i] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        return iv
    }

    fun frameAad(roomId: String, from: String, to: String, id: String): ByteArray =
        "2|$roomId|$from|$to|$id".toByteArray(Charsets.UTF_8)

    /** Returns ciphertext || 16-byte GCM tag. */
    fun encryptFrame(
        key: ByteArray, seq: Long, aad: ByteArray, plaintext: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, frameIv(seq)),
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /** [ciphertextWithTag] is ciphertext || tag; throws on auth failure. */
    fun decryptFrame(
        key: ByteArray, iv: ByteArray, aad: ByteArray, ciphertextWithTag: ByteArray,
    ): ByteArray {
        require(iv.size == 12) { "bad iv" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, iv),
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    /** seq encoded in an iv, or -1 when the iv is not seq-shaped. */
    fun seqFromIv(iv: ByteArray): Long {
        if (iv.size != 12) return -1L
        if (iv[0] != 0.toByte() || iv[1] != 0.toByte() ||
            iv[2] != 0.toByte() || iv[3] != 0.toByte()
        ) return -1L
        var value = 0L
        for (i in 4 until 12) value = (value shl 8) or (iv[i].toLong() and 0xFF)
        return value
    }

    // ---- manual short code (§5.1) ---------------------------------------------

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** Normalize user input: uppercase, strip separators, map lookalikes. */
    fun normalizeManualCode(raw: String): String =
        raw.uppercase()
            .filter { it.isLetterOrDigit() }
            .map {
                when (it) {
                    'O' -> '0'
                    'I', 'L' -> '1'
                    'U' -> 'V'
                    else -> it
                }
            }
            .joinToString("")

    fun isValidManualCode(raw: String): Boolean {
        val code = normalizeManualCode(raw)
        return code.length == 8 && code.all { it in CROCKFORD }
    }
}
