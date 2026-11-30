package com.xiaozhu.zftransfer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The camera's hotspot as read from 0x2004. The password never appears in [toString]. */
data class CameraHotspot(val ssid: String, val password: String, val security: Int) {
    override fun toString() = "CameraHotspot(ssid=$ssid, password=***, security=$security)"
    fun toWifiProfile() = WifiProfile(ssid, password)
}

/**
 * Decodes characteristic 0x2004 ("connection configuration") read after the Bluetooth handshake.
 *
 * Layout (102 bytes, structure from birdcam, MIT): 1-byte bitmap (bit 0 = Wi-Fi block present), 32-byte SSID,
 * 64-byte password, 1-byte security type, 4-byte Bluetooth block. SSID and password are encrypted with
 * Blowfish-CBC, IV = 0, under a key derived from this connection's handshake.
 *
 * Key derivation as described in docs/开发记录.md (2026-11-08):
 *   secret = (low 32 bits of our stage-1 timestamp) << 32 | (low 32 bits of the camera's stage-2 nonce),
 *            with its lowest byte replaced by the salt index;
 *   seed   = handshake MAC over (stage-4 last 8 bytes, our identity, secret);
 *   key    = the seed's 8 bytes, little-endian, as a standard Blowfish key.
 *
 * On a real Zf on 2026-11-23 the first four readings below did not decode, so details are still open: the salt
 * index base, the key byte order, and whether CBC restarts per field. [decode] tries those readings and accepts
 * only a result that parses as a valid hotspot; the matched reading is logged (no secrets) so it can be pinned.
 */
object NikonConnectionConfig {
    const val SIZE = 102
    private const val SSID_OFFSET = 1
    private const val SSID_LENGTH = 32
    private const val PASSWORD_OFFSET = SSID_OFFSET + SSID_LENGTH
    private const val PASSWORD_LENGTH = 64
    private const val SECURITY_OFFSET = PASSWORD_OFFSET + PASSWORD_LENGTH

    /** How the 8 seed bytes (big-endian, high word first) become the Blowfish key. */
    enum class KeyOrder {
        /** Whole 64-bit value little-endian (seed reversed). */
        LITTLE_ENDIAN,
        /** As computed, high word first. */
        BIG_ENDIAN,
        /** Each 32-bit word little-endian, high word first. */
        WORD_LITTLE_ENDIAN,
        /** Low word first, each word big-endian. */
        WORD_SWAPPED,
    }

    /** Whether SSID and password are separate CBC runs (IV 0 each) or one run over both fields. */
    enum class Chain { PER_FIELD, CONTINUOUS }

    data class Variant(val saltIndexOffset: Int, val keyOrder: KeyOrder, val chain: Chain = Chain.PER_FIELD)

    /** Tried in order; the first is the reading the development notes describe. */
    val VARIANTS: List<Variant> = buildList {
        add(Variant(0, KeyOrder.LITTLE_ENDIAN, Chain.PER_FIELD))
        for (chain in Chain.values()) for (order in KeyOrder.values()) for (offset in listOf(0, 1)) {
            val v = Variant(offset, order, chain)
            if (v !in this) add(v)
        }
    }

    private fun words(bytes: ByteArray, from: Int): IntArray {
        val b = ByteBuffer.wrap(bytes, from, 8).order(ByteOrder.BIG_ENDIAN)
        return intArrayOf(b.getInt(), b.getInt())
    }

    /** The 8-byte session seed, big-endian (high word first). */
    fun sessionSeed(stage1: ByteArray, stage2: ByteArray, stage4: ByteArray, saltIndex: Int): ByteArray {
        require(stage1.size == 17 && stage2.size == 17 && stage4.size == 17)
        val ours = words(stage1, 1)
        val identity = words(stage1, 9)
        val camera = words(stage2, 1)
        val tail = words(stage4, 9)
        val secretHigh = ours[1]
        val secretLow = (camera[1] and 0xFFFFFF00.toInt()) or (saltIndex and 0xFF)
        val seed = NikonHandshake.mac(intArrayOf(tail[0], tail[1], identity[0], identity[1], secretHigh, secretLow))
        return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(seed[0]).putInt(seed[1]).array()
    }

    fun sessionKey(seed: ByteArray, order: KeyOrder): ByteArray {
        require(seed.size == 8)
        val index = when (order) {
            KeyOrder.LITTLE_ENDIAN -> intArrayOf(7, 6, 5, 4, 3, 2, 1, 0)
            KeyOrder.BIG_ENDIAN -> intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
            KeyOrder.WORD_LITTLE_ENDIAN -> intArrayOf(3, 2, 1, 0, 7, 6, 5, 4)
            KeyOrder.WORD_SWAPPED -> intArrayOf(4, 5, 6, 7, 0, 1, 2, 3)
        }
        return ByteArray(8) { seed[index[it]] }
    }

    private fun cipher(key: ByteArray, mode: Int) = Cipher.getInstance("Blowfish/CBC/NoPadding").apply {
        init(mode, SecretKeySpec(key, "Blowfish"), IvParameterSpec(ByteArray(8)))
    }

    /** Text up to the first NUL, or null if it is empty, too long, or not printable ASCII. */
    private fun cString(bytes: ByteArray, maxLength: Int): String? {
        val end = bytes.indexOf(0.toByte()).let { if (it < 0) bytes.size else it }
        if (end == 0 || end > maxLength) return null
        val text = bytes.copyOfRange(0, end)
        if (!text.all { it.toInt() in 0x20..0x7E }) return null
        return String(text, Charsets.US_ASCII)
    }

    /** Decrypts with one key; returns null unless the result is a plausible, valid hotspot. */
    fun decrypt(blob: ByteArray, key: ByteArray, chain: Chain = Chain.PER_FIELD): CameraHotspot? {
        if (blob.size < SECURITY_OFFSET + 1) return null
        if (blob[0].toInt() and 0x01 == 0) return null
        val ssidBytes: ByteArray
        val passwordBytes: ByteArray
        if (chain == Chain.PER_FIELD) {
            ssidBytes = cipher(key, Cipher.DECRYPT_MODE).doFinal(blob, SSID_OFFSET, SSID_LENGTH)
            passwordBytes = cipher(key, Cipher.DECRYPT_MODE).doFinal(blob, PASSWORD_OFFSET, PASSWORD_LENGTH)
        } else {
            val both = cipher(key, Cipher.DECRYPT_MODE).doFinal(blob, SSID_OFFSET, SSID_LENGTH + PASSWORD_LENGTH)
            ssidBytes = both.copyOfRange(0, SSID_LENGTH)
            passwordBytes = both.copyOfRange(SSID_LENGTH, SSID_LENGTH + PASSWORD_LENGTH)
        }
        val ssid = cString(ssidBytes, SSID_LENGTH) ?: return null
        val password = cString(passwordBytes, 63) ?: return null
        val hotspot = CameraHotspot(ssid, password, blob[SECURITY_OFFSET].toInt() and 0xFF)
        return hotspot.takeIf { it.toWifiProfile().valid() }
    }

    /** Tries the readings in [VARIANTS]; returns the hotspot or null. Never logs the password. */
    fun decode(
        blob: ByteArray, stage1: ByteArray, stage2: ByteArray, stage4: ByteArray, saltIndex: Int,
        log: (String) -> Unit = {},
    ): CameraHotspot? {
        if (blob.size != SIZE) {
            log("0x2004 has ${blob.size} bytes, expected $SIZE; not decoded")
            return null
        }
        for (variant in VARIANTS) {
            val seed = sessionSeed(stage1, stage2, stage4, saltIndex + variant.saltIndexOffset)
            val hotspot = runCatching { decrypt(blob, sessionKey(seed, variant.keyOrder), variant.chain) }.getOrNull() ?: continue
            log("0x2004 decoded with salt+${variant.saltIndexOffset}, key ${variant.keyOrder}, ${variant.chain}: ssid=${hotspot.ssid}, security=${hotspot.security}")
            return hotspot
        }
        log("0x2004 could not be decoded with any of ${VARIANTS.size} key readings")
        return null
    }
}
