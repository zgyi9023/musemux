package org.museswitcher.android

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.museswitcher.android.data.remote.PairPayloadResult
import org.museswitcher.android.data.remote.RemoteCrypto
import org.museswitcher.android.data.remote.RemotePairing

/**
 * Bound-device remote protocol tests (docs/remote-relay.md §6.6 vector
 * first — both ends must pass it before interop).
 */
class RemoteCryptoTest {

    private fun hex(text: String): ByteArray =
        text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun testVectorHkdfAndAesGcm() {
        val ikm = hex("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff")
        val salt = RemoteCrypto.sha256("musemux-test-transcript".toByteArray(Charsets.UTF_8))
        assertEquals(
            "6804202583e50dde64a47b6885aff6a72c1e9c2f0ced472edd77c8951f2dca3f",
            salt.toHex(),
        )
        val kC2H = RemoteCrypto.hkdfSha256(
            ikm, salt, "musemux-remote/v2/c2h".toByteArray(Charsets.UTF_8), 32,
        )
        assertEquals(
            "6e3b052624b6c7024f113e320ba7eba202ab09f896276462fb5f3207a755e4d2",
            kC2H.toHex(),
        )
        val iv = hex("000000000000000000000001")
        assertArrayEquals(iv, RemoteCrypto.frameIv(1))
        assertEquals(1L, RemoteCrypto.seqFromIv(iv))
        val plaintext =
            """{"id":"msg1","method":"relay.dispatchMembers","params":{},"ts":1700000000000,"dir":"c2h","roomId":"roomtest","seq":1}"""
        val aad = RemoteCrypto.frameAad("roomtest", "devtest", "host", "msg1")
        assertEquals("2|roomtest|devtest|host|msg1", aad.toString(Charsets.UTF_8))
        val sealed = RemoteCrypto.encryptFrame(
            kC2H, 1, aad, plaintext.toByteArray(Charsets.UTF_8),
        )
        val expectedCt = RemoteCrypto.b64Decode(
            "ieLzls7Z/tT250h4hqiDiY4HGJgUx/8mEYPsyE0Q4n5u/ZpDiMG2pSkD4rtwclIy7y+" +
                "PkoJJtzoFRwTq6g9EuyQaSO6oaYjTGtmwAeZ6dJJDDz9+8wr+d2yvIz2m+QQEA8jJ5fNLlZni7uCVRV+dgqtxRGrM",
        )
        val expectedTag = RemoteCrypto.b64Decode("+RwuQ7kuGyq8tFay/nTxPg==")
        assertArrayEquals(expectedCt + expectedTag, sealed)
        assertEquals(
            plaintext,
            RemoteCrypto.decryptFrame(kC2H, iv, aad, sealed).toString(Charsets.UTF_8),
        )
    }

    @Test
    fun ecdhBothSidesDeriveSameKeysAndSas() {
        val clientEph = RemoteCrypto.generateEphemeralKeyPair()
        val hostEph = RemoteCrypto.generateEphemeralKeyPair()
        val clientPub = RemoteCrypto.ephPubX963(clientEph.public)
        val hostPub = RemoteCrypto.ephPubX963(hostEph.public)
        assertEquals(65, clientPub.size)
        assertEquals(0x04.toByte(), clientPub[0])

        val sharedClient = RemoteCrypto.ecdhShared(
            clientEph.private, RemoteCrypto.ephPubFromX963(hostPub),
        )
        val sharedHost = RemoteCrypto.ecdhShared(
            hostEph.private, RemoteCrypto.ephPubFromX963(clientPub),
        )
        assertEquals(32, sharedClient.size)
        assertArrayEquals(sharedClient, sharedHost)

        val transcript = RemoteCrypto.transcript(
            roomId = "room1234567890",
            deviceId = "devDeviceId12345678901",
            hostDeviceId = "hostDeviceId1234567890",
            idPub = "idPubString",
            hostIdPub = "hostIdPubString",
            ephPubC = RemoteCrypto.b64UrlEncode(clientPub),
            ephPubH = RemoteCrypto.b64UrlEncode(hostPub),
            nonceC = "nonceC",
            nonceH = "nonceH",
        )
        val keysA = RemoteCrypto.deriveSessionKeys(sharedClient, transcript)
        val keysB = RemoteCrypto.deriveSessionKeys(sharedHost, transcript)
        assertArrayEquals(keysA.c2h, keysB.c2h)
        assertArrayEquals(keysA.h2c, keysB.h2c)
        assertFalse(keysA.c2h.contentEquals(keysA.h2c))

        val sas = RemoteCrypto.sasCode(transcript)
        assertEquals(6, sas.length)
        assertTrue(sas.all { it.isDigit() })
        assertEquals(sas, RemoteCrypto.sasCode(transcript))
    }

    @Test
    fun identitySignVerifyAndDeviceId() {
        val identity = RemoteCrypto.generateEphemeralKeyPair()
        val der = identity.public.encoded
        val deviceId = RemoteCrypto.deviceIdFor(der)
        assertEquals(22, deviceId.length)
        assertEquals(deviceId, RemoteCrypto.deviceIdFor(der))
        assertEquals(16, RemoteCrypto.hostFingerprint(der).length)

        val text = RemoteCrypto.helloSignText(
            "room1234567890", deviceId, RemoteCrypto.b64UrlEncode(der),
            "eph", "nonce", 1700000000000L,
        )
        val signature = RemoteCrypto.sign(identity.private, text)
        val parsed = RemoteCrypto.publicKeyFromSpki(der)
        assertTrue(RemoteCrypto.verify(parsed, text, signature))
        assertFalse(RemoteCrypto.verify(parsed, "$text ", signature))
        assertFalse(RemoteCrypto.verify(parsed, text, ByteArray(8)))
    }

    @Test
    fun pairTokenMacIsDeterministicAndBound() {
        val pt = ByteArray(16) { it.toByte() }
        val mac = RemoteCrypto.pairTokenMac(pt, "room1", "dev1", "eph1", "nonce1")
        assertEquals(mac, RemoteCrypto.pairTokenMac(pt, "room1", "dev1", "eph1", "nonce1"))
        assertFalse(mac == RemoteCrypto.pairTokenMac(pt, "room2", "dev1", "eph1", "nonce1"))
        assertFalse(mac.contains('='))
    }

    @Test
    fun frameRoundTripAndTamperDetection() {
        val key = RemoteCrypto.randomBytes(32)
        val aad = RemoteCrypto.frameAad("room", "from", "to", "id1")
        val sealed = RemoteCrypto.encryptFrame(
            key, 42, aad, "hello".toByteArray(Charsets.UTF_8),
        )
        assertEquals(
            "hello",
            RemoteCrypto.decryptFrame(key, RemoteCrypto.frameIv(42), aad, sealed)
                .toString(Charsets.UTF_8),
        )
        val tampered = sealed.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        var threw = false
        try {
            RemoteCrypto.decryptFrame(key, RemoteCrypto.frameIv(42), aad, tampered)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue(threw)
        // Wrong AAD (relay rewriting frame id) must also fail.
        threw = false
        try {
            RemoteCrypto.decryptFrame(
                key, RemoteCrypto.frameIv(42),
                RemoteCrypto.frameAad("room", "from", "to", "id2"), sealed,
            )
        } catch (_: Exception) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(-1L, RemoteCrypto.seqFromIv(ByteArray(12) { 1 }))
    }

    @Test
    fun manualCodeNormalization() {
        assertEquals("01234567", RemoteCrypto.normalizeManualCode("o123-4567"))
        assertEquals("11ABCDEFGH".take(8), RemoteCrypto.normalizeManualCode("ilabcdef"))
        assertTrue(RemoteCrypto.isValidManualCode("ABCD2345"))
        assertFalse(RemoteCrypto.isValidManualCode("ABCD234"))
        assertFalse(RemoteCrypto.isValidManualCode("ABCD234!"))
    }

    @Test
    fun pairPayloadParsing() {
        val nowSec = 1_700_000_000L
        val pt = RemoteCrypto.b64UrlEncode(ByteArray(16) { 7 })
        val payload = "musemux://pair?v=2" +
            "&relay=https%3A%2F%2Frelay.example.com" +
            "&room=0123456789abcdef0123456789abcdef" +
            "&host=hostDeviceId1234567890" +
            "&hfp=0123456789abcdef" +
            "&pt=$pt&exp=${nowSec + 300}"
        val ok = RemotePairing.parsePairPayload(payload, nowSec)
        assertTrue(ok is PairPayloadResult.Ok)
        ok as PairPayloadResult.Ok
        assertEquals("https://relay.example.com", ok.payload.relayUrl)
        assertEquals("0123456789abcdef0123456789abcdef", ok.payload.roomId)
        assertEquals(pt, ok.payload.pairToken)

        // Pasted with surrounding text still parses.
        assertTrue(
            RemotePairing.parsePairPayload("配对串：$payload 请扫码", nowSec)
                is PairPayloadResult.Ok,
        )
        // Expired, wrong version, http public relay, short pt all rejected.
        assertTrue(
            RemotePairing.parsePairPayload(
                payload.replace("exp=${nowSec + 300}", "exp=${nowSec - 1000}"), nowSec,
            ) is PairPayloadResult.Error,
        )
        assertTrue(
            RemotePairing.parsePairPayload(payload.replace("v=2", "v=1"), nowSec)
                is PairPayloadResult.Error,
        )
        assertTrue(
            RemotePairing.parsePairPayload(
                payload.replace("https%3A%2F%2F", "http%3A%2F%2F"), nowSec,
            ) is PairPayloadResult.Error,
        )
        assertTrue(
            RemotePairing.parsePairPayload("https://example.com", nowSec)
                is PairPayloadResult.Error,
        )
    }

    @Test
    fun relayUrlRulesAndWebSocketUrl() {
        assertEquals(null, RemotePairing.validateRelayUrl("https://relay.example.com"))
        assertEquals(null, RemotePairing.validateRelayUrl("http://192.168.1.10:8787"))
        assertEquals(null, RemotePairing.validateRelayUrl("http://100.64.1.76:8787"))
        assertTrue(RemotePairing.validateRelayUrl("http://relay.example.com") != null)
        assertTrue(RemotePairing.validateRelayUrl("ftp://relay.example.com") != null)
        assertTrue(RemotePairing.validateRelayUrl("") != null)
        assertEquals(
            "wss://relay.example.com/ws?room=room123456&role=client&device=dev123",
            RemotePairing.webSocketUrl("https://relay.example.com/", "room123456", "dev123"),
        )
        assertEquals(
            "https://relay.example.com",
            RemotePairing.normalizeRelayUrl("wss://relay.example.com/"),
        )
    }

    @Test
    fun qrEncodeDecodeRoundTrip() {
        val text = "musemux://pair?v=2&relay=https%3A%2F%2Frelay.example.com" +
            "&room=0123456789abcdef0123456789abcdef&host=hostDeviceId1234567890" +
            "&hfp=0123456789abcdef&pt=AAAAAAAAAAAAAAAAAAAAAA&exp=1700000300"
        val size = 480
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val yData = ByteArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                yData[y * size + x] = if (matrix[x, y]) 0 else 255.toByte()
            }
        }
        val source = PlanarYUVLuminanceSource(yData, size, size, 0, 0, size, size, false)
        val result = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
        assertEquals(text, result.text)
        assertTrue(
            RemotePairing.parsePairPayload(result.text, 1_700_000_000L)
                is PairPayloadResult.Ok,
        )
    }
}
