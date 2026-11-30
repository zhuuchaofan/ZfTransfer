package com.xiaozhu.zftransfer

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class NikonConnectionConfigTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Synthetic handshake: our stage 1, camera stage 2 (proof not needed here), camera stage 4.
    private val stage1 = hex("01" + "1122334455667788" + "0102030405060708")
    private val stage2 = hex("02" + "aabbccddeeff0011" + "0000000000000000")
    private val stage4 = hex("04" + "aabbccddeeff0011" + "9988776655443322")
    private val hotspot = CameraHotspot("NIKON_Z_f_00000_SnapBridge", "test1234", 1)

    private fun encrypt(h: CameraHotspot, key: ByteArray): ByteArray {
        fun enc(b: ByteArray) = Cipher.getInstance("Blowfish/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "Blowfish"), IvParameterSpec(ByteArray(8)))
        }.doFinal(b)
        return byteArrayOf(0x03) +
            enc(h.ssid.toByteArray(Charsets.US_ASCII).copyOf(32)) +
            enc(h.password.toByteArray(Charsets.US_ASCII).copyOf(64)) +
            byteArrayOf(h.security.toByte()) + hex("000001ec")
    }

    private fun keyFor(saltIndex: Int, order: NikonConnectionConfig.KeyOrder) =
        NikonConnectionConfig.sessionKey(NikonConnectionConfig.sessionSeed(stage1, stage2, stage4, saltIndex), order)

    @Test fun seedFollowsDocumentedDerivation() {
        val secretHigh = 0x55667788                       // low 32 bits of our stage-1 timestamp
        val secretLow = (0xeeff0011.toInt() and 0xFFFFFF00.toInt()) or 4  // camera nonce low 32 bits, low byte = salt index
        val expected = NikonHandshake.mac(intArrayOf(0x99887766.toInt(), 0x55443322, 0x01020304, 0x05060708, secretHigh, secretLow))
        val seed = NikonConnectionConfig.sessionSeed(stage1, stage2, stage4, 4)
        assertEquals("%08x%08x".format(expected[0], expected[1]), seed.joinToString("") { "%02x".format(it) })
        assertArrayEquals(seed.reversedArray(), NikonConnectionConfig.sessionKey(seed, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
    }

    @Test fun decodesHotspotWithDocumentedKey() {
        val blob = encrypt(hotspot, keyFor(4, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
        assertEquals(NikonConnectionConfig.SIZE, blob.size)
        assertEquals(hotspot, NikonConnectionConfig.decode(blob, stage1, stage2, stage4, 4))
    }

    @Test fun fallsBackToAlternativeReadings() {
        val oneBased = encrypt(hotspot, keyFor(5, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
        assertEquals(hotspot, NikonConnectionConfig.decode(oneBased, stage1, stage2, stage4, 4))
        val bigEndian = encrypt(hotspot, keyFor(4, NikonConnectionConfig.KeyOrder.BIG_ENDIAN))
        assertEquals(hotspot, NikonConnectionConfig.decode(bigEndian, stage1, stage2, stage4, 4))
    }

    @Test fun decodesWordOrderAndContinuousChainReadings() {
        val wordLe = encrypt(hotspot, keyFor(4, NikonConnectionConfig.KeyOrder.WORD_LITTLE_ENDIAN))
        assertEquals(hotspot, NikonConnectionConfig.decode(wordLe, stage1, stage2, stage4, 4))
        val swapped = encrypt(hotspot, keyFor(5, NikonConnectionConfig.KeyOrder.WORD_SWAPPED))
        assertEquals(hotspot, NikonConnectionConfig.decode(swapped, stage1, stage2, stage4, 4))

        // One CBC run over SSID and password together.
        val key = keyFor(4, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN)
        val plain = hotspot.ssid.toByteArray(Charsets.US_ASCII).copyOf(32) + hotspot.password.toByteArray(Charsets.US_ASCII).copyOf(64)
        val enc = Cipher.getInstance("Blowfish/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "Blowfish"), IvParameterSpec(ByteArray(8)))
        }.doFinal(plain)
        val continuous = byteArrayOf(0x03) + enc + byteArrayOf(1) + hex("000001ec")
        assertEquals(hotspot, NikonConnectionConfig.decode(continuous, stage1, stage2, stage4, 4))
    }

    @Test fun keyOrdersPermuteSeedBytes() {
        val seed = hex("0011223344556677")
        fun k(o: NikonConnectionConfig.KeyOrder) = NikonConnectionConfig.sessionKey(seed, o).joinToString("") { "%02x".format(it) }
        assertEquals("7766554433221100", k(NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
        assertEquals("0011223344556677", k(NikonConnectionConfig.KeyOrder.BIG_ENDIAN))
        assertEquals("3322110077665544", k(NikonConnectionConfig.KeyOrder.WORD_LITTLE_ENDIAN))
        assertEquals("4455667700112233", k(NikonConnectionConfig.KeyOrder.WORD_SWAPPED))
        assertEquals(16, NikonConnectionConfig.VARIANTS.size)
        assertEquals(NikonConnectionConfig.Variant(0, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN), NikonConnectionConfig.VARIANTS.first())
    }

    @Test fun rejectsWrongKeyMissingWifiBlockAndBadSize() {
        val blob = encrypt(hotspot, keyFor(4, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
        assertNull(NikonConnectionConfig.decode(blob, stage1, stage2, stage4, 0))
        assertNull(NikonConnectionConfig.decode(blob.copyOf().also { it[0] = 0x02 }, stage1, stage2, stage4, 4))
        assertNull(NikonConnectionConfig.decode(blob.copyOf(100), stage1, stage2, stage4, 4))
        assertNull(NikonConnectionConfig.decode(ByteArray(102), stage1, stage2, stage4, 4))
    }

    @Test fun rejectsPasswordShorterThanWpa2Minimum() {
        val short = CameraHotspot("NIKON_Z_f_00000_SnapBridge", "abc", 1)
        val blob = encrypt(short, keyFor(4, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
        assertNull(NikonConnectionConfig.decode(blob, stage1, stage2, stage4, 4))
    }

    @Test fun passwordNeverAppearsInToStringOrLog() {
        val logs = mutableListOf<String>()
        val blob = encrypt(hotspot, keyFor(4, NikonConnectionConfig.KeyOrder.LITTLE_ENDIAN))
        NikonConnectionConfig.decode(blob, stage1, stage2, stage4, 4) { logs += it }
        assertFalse(hotspot.toString().contains("test1234"))
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.none { it.contains("test1234") })
    }

    @Test fun saltIndexMatchesStage3Salt() {
        val ts = hex("1122334455667788"); val id = hex("0102030405060708")
        val s1 = NikonHandshake.stage1(ts, id)
        val camera = intArrayOf(0xaabbccdd.toInt(), 0xeeff0011.toInt())
        // salt[2] = (0x24471f11, 0x8b5ea1fc)
        val proof = NikonHandshake.mac(intArrayOf(0x24471f11, 0x8b5ea1fc.toInt(), camera[0], camera[1], 0x11223344, 0x55667788))
        val s2 = hex("02aabbccddeeff0011" + "%08x%08x".format(proof[0], proof[1]))
        assertEquals(2, NikonHandshake.saltIndex(s1, s2))
        assertNotNull(NikonHandshake.stage3(s1, s2))
        assertNull(NikonHandshake.saltIndex(s1, ByteArray(17)))
    }
}
