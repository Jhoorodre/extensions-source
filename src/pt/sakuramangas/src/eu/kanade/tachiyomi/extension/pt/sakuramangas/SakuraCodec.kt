@file:OptIn(ExperimentalUnsignedTypes::class)

package eu.kanade.tachiyomi.extension.pt.sakuramangas

import keiyoushi.utils.aesGcm
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64

internal const val OBRAS_KEY = "S4kur4_Fl0w3r_K3y_S3cr3t_2026"
internal const val MANGA_ENC_KEY = "SakuraCSS"
internal const val POLY_AUTH_KEY = "CvqaUvz9fNSJn9nQrcPabDJaaRm2usjT"

private val V4_REGEX = Regex("""^v4:[A-Za-z0-9_-]+$""")
private val RANDOM = SecureRandom()

internal fun base64UrlDecode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

internal fun base64UrlEncode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun parseHydraChallengeJson(challenge: String?): String? {
    if (challenge == null || !challenge.startsWith("H1.")) return null
    val parts = challenge.split(".")
    if (parts.size != 3) return null
    return runCatching { base64UrlDecode(parts[1]).decodeToString() }.getOrNull()
}

internal fun decodeObrasPayload(payloadB64: String, key: String = OBRAS_KEY): String {
    val raw = Base64.getDecoder().decode(payloadB64)
    val keyBytes = key.toByteArray(Charsets.ISO_8859_1)
    val out = ByteArray(raw.size)
    for (i in raw.indices) {
        val k = keyBytes[i % keyBytes.size].toInt() and 0xFF
        val b = raw[i].toInt() and 0xFF
        out[i] = (((b xor k) - k - i) and 0xFF).toByte()
    }
    return out.decodeToString()
}

internal fun decodeMangaEnc(encB64: String, key: String = MANGA_ENC_KEY): String {
    val raw = Base64.getDecoder().decode(encB64)
    val keyBytes = key.toByteArray(Charsets.ISO_8859_1)
    val b64Chars = ByteArray(raw.size)
    for (i in raw.indices) {
        b64Chars[i] = (raw[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte()
    }
    return Base64.getDecoder().decode(b64Chars).decodeToString()
}

private fun fnv1a32(buf: ByteArray, start: Int, end: Int, seed: UInt): UInt {
    var h = seed
    for (i in start until end) {
        h = (h xor (buf[i].toInt() and 0xFF).toUInt()) * 0x01000193u
    }
    return h
}

internal fun decodeV4(text: String?, key: String = POLY_AUTH_KEY): String? {
    if (text == null || !V4_REGEX.matches(text)) return null
    val buf = runCatching { base64UrlDecode(text.substring(3)) }.getOrNull() ?: return null
    val n = buf.size - 4
    if (n < 5) return null

    val keyBuf = key.toByteArray(Charsets.ISO_8859_1)
    val seed = fnv1a32(keyBuf, 0, keyBuf.size, 2166136261u)
    var st = fnv1a32(buf, 0, 4, seed).let { if (it == 0u) 2654435769u else it }
    var prev = (st and 0xFFu).toInt()

    fun nextU32(): UInt {
        st = st xor (st shl 13)
        st = st xor (st shr 17)
        st = st xor (st shl 5)
        return st
    }

    val sb = IntArray(256) { it }
    for (i in 255 downTo 1) {
        val j = (nextU32() % (i + 1).toUInt()).toInt()
        val tmp = sb[i]
        sb[i] = sb[j]
        sb[j] = tmp
    }
    val inv = IntArray(256)
    for (i in 0..255) {
        inv[sb[i]] = i
    }

    val perm = IntArray(n) { it }
    for (i in n - 1 downTo 1) {
        val j = (nextU32() % (i + 1).toUInt()).toInt()
        val tmp = perm[i]
        perm[i] = perm[j]
        perm[j] = tmp
    }

    val out = ByteArray(n)
    for (i in 0 until n) {
        val mask = ((nextU32() shr 8) and 0xFFu).toInt()
        val ct = buf[4 + perm[i]].toInt() and 0xFF
        out[i] = (((inv[ct] xor prev) - mask) and 0xFF).toByte()
        prev = ct
    }

    val plen = n - 4
    val expected = (
        ((out[plen].toInt() and 0xFF) shl 24) or
            ((out[plen + 1].toInt() and 0xFF) shl 16) or
            ((out[plen + 2].toInt() and 0xFF) shl 8) or
            (out[plen + 3].toInt() and 0xFF)
        ).toUInt()
    if (fnv1a32(out, 0, plen, 2166136261u) != expected) return null
    return String(out, 0, plen, Charsets.ISO_8859_1)
}

private fun rotl32(x: UInt, n: Int): UInt = (x shl n) or (x shr (32 - n))

private fun mix32(h0: UInt): UInt {
    var h = h0
    h = (h xor (h shr 16)) * 2246822507u
    h = (h xor (h shr 13)) * 3266489909u
    return h xor (h shr 16)
}

private fun tsukiNextU32(s: UIntArray): UInt {
    val r = rotl32(s[1] * 5u, 7) * 9u
    val t = s[1] shl 9
    s[2] = s[2] xor s[0]
    s[3] = s[3] xor s[1]
    s[1] = s[1] xor s[2]
    s[0] = s[0] xor s[3]
    s[2] = s[2] xor t
    s[3] = rotl32(s[3], 11)
    return r
}

private fun tsukiAbsorbByte(a: UIntArray, b: Int) {
    val v = (b and 0xFF).toUInt()
    a[0] = (a[0] xor v) * 16777619u
    a[1] = (a[1] xor v) * 2654435761u
    a[2] = (a[2] xor v) * 2246822519u
    a[3] = (a[3] xor v) * 3266489917u
}

private fun tsukiAbsorbLatin1(a: UIntArray, data: String) {
    for (ch in data) {
        tsukiAbsorbByte(a, ch.code and 0xFF)
    }
    tsukiAbsorbByte(a, 0)
}

private fun tsukiInitState(keyLatin1: String, mode: Int, rawChallenge: String, iv: ByteArray): Pair<UIntArray, IntArray> {
    val acc = uintArrayOf(2166136261u, 2654435769u, 2246822507u, 3266489909u)
    tsukiAbsorbLatin1(acc, "sakura-tsuki-v1")
    tsukiAbsorbByte(acc, if (mode == 1) 1 else 0)
    tsukiAbsorbByte(acc, 0)
    tsukiAbsorbLatin1(acc, rawChallenge)
    tsukiAbsorbLatin1(acc, keyLatin1)
    for (i in 0 until 12) {
        tsukiAbsorbByte(acc, iv[i].toInt() and 0xFF)
    }

    val st = uintArrayOf(
        mix32(acc[0] xor rotl32(acc[3], 13)),
        mix32(acc[1] xor rotl32(acc[0], 17)),
        mix32(acc[2] xor rotl32(acc[1], 5)),
        mix32(acc[3] xor rotl32(acc[2], 23)),
    )
    if ((st[0] or st[1] or st[2] or st[3]) == 0u) {
        st[0] = 2654435769u
    }

    val sb = IntArray(256) { it }
    for (i in 255 downTo 1) {
        val j = (tsukiNextU32(st) % (i + 1).toUInt()).toInt()
        val tmp = sb[i]
        sb[i] = sb[j]
        sb[j] = tmp
    }
    return st to sb
}

internal fun tsukiSeal(
    innerLatin1: String,
    keyLatin1: String,
    mode: Int,
    rawChallenge: String,
    iv: ByteArray? = null,
): String {
    val plain = innerLatin1.toByteArray(Charsets.ISO_8859_1)
    val ivBytes = iv ?: ByteArray(12).also { RANDOM.nextBytes(it) }
    val n = plain.size
    val (st, sb) = tsukiInitState(keyLatin1, mode, rawChallenge, ivBytes)

    var chain = (tsukiNextU32(st) and 0xFFu).toInt()
    var tagA = tsukiNextU32(st)
    var tagB = tsukiNextU32(st) or 1u
    var w = 0u
    val out = ByteArray(12 + n + 8)
    ivBytes.copyInto(out, 0, 0, 12)

    for (i in 0 until n) {
        val lane = i and 3
        if (lane == 0) w = tsukiNextU32(st)
        val z = sb[plain[i].toInt() and 0xFF] xor ((w shr (lane shl 3)) and 0xFFu).toInt()
        val c = (z + chain) and 0xFF
        out[12 + i] = c.toByte()
        chain = c
        val cu = c.toUInt()
        tagA = (tagA xor cu) * 16777619u
        tagB = (tagB + cu) * 2654435761u
    }

    val nu = n.toUInt()
    val f = mix32(tagA xor nu xor rotl32(tagB, 16))
    val s = mix32(tagB xor f xor (nu * 2246822507u))
    writeLittleEndianUInt(out, 12 + n, f)
    writeLittleEndianUInt(out, 12 + n + 4, s)
    return "T1.${base64UrlEncode(out)}"
}

internal fun tsukiOpen(encoded: String, keyLatin1: String, mode: Int, rawChallenge: String): String? {
    if (!encoded.startsWith("T1.")) return null
    val raw = runCatching { base64UrlDecode(encoded.substring(3)) }.getOrNull() ?: return null
    if (raw.size < 20) return null

    val n = raw.size - 20
    val (st, sb) = tsukiInitState(keyLatin1, mode, rawChallenge, raw.copyOfRange(0, 12))
    val inv = IntArray(256)
    for (i in 0..255) {
        inv[sb[i]] = i
    }

    var chain = (tsukiNextU32(st) and 0xFFu).toInt()
    var tagA = tsukiNextU32(st)
    var tagB = tsukiNextU32(st) or 1u
    var w = 0u
    val out = ByteArray(n)

    for (i in 0 until n) {
        val lane = i and 3
        if (lane == 0) w = tsukiNextU32(st)
        val c = raw[12 + i].toInt() and 0xFF
        out[i] = inv[((c - chain) and 0xFF) xor ((w shr (lane shl 3)) and 0xFFu).toInt()].toByte()
        chain = c
        val cu = c.toUInt()
        tagA = (tagA xor cu) * 16777619u
        tagB = (tagB + cu) * 2654435761u
    }

    val nu = n.toUInt()
    val f = mix32(tagA xor nu xor rotl32(tagB, 16))
    val s = mix32(tagB xor f xor (nu * 2246822507u))
    val expected = ByteArray(8)
    writeLittleEndianUInt(expected, 0, f)
    writeLittleEndianUInt(expected, 4, s)
    for (i in 0 until 8) {
        if (raw[12 + n + i] != expected[i]) return null
    }
    return String(out, Charsets.ISO_8859_1)
}

private fun writeLittleEndianUInt(dst: ByteArray, offset: Int, value: UInt) {
    dst[offset] = (value and 0xFFu).toByte()
    dst[offset + 1] = ((value shr 8) and 0xFFu).toByte()
    dst[offset + 2] = ((value shr 16) and 0xFFu).toByte()
    dst[offset + 3] = ((value shr 24) and 0xFFu).toByte()
}

internal fun isSkpgEnvelope(blob: ByteArray): Boolean = blob.size >= 34 &&
    blob[0] == 'S'.code.toByte() &&
    blob[1] == 'K'.code.toByte() &&
    blob[2] == 'P'.code.toByte() &&
    blob[3] == 'G'.code.toByte() &&
    blob[4].toInt() == 1 &&
    blob[5].toInt() in 1..2

internal fun decryptSkpgPage(
    blob: ByteArray,
    key: ByteArray,
    chapterId: Long,
    page: Int,
    isGif: Boolean? = null,
): ByteArray? {
    if (key.size != 32 || !isSkpgEnvelope(blob)) return null
    if (isGif != null && (blob[5].toInt() == 2) != isGif) return null
    val aad = ByteBuffer.allocate(18)
        .put(blob, 0, 6)
        .putLong(chapterId)
        .putInt(page)
        .array()
    val iv = blob.copyOfRange(6, 18)
    val ctAndTag = blob.copyOfRange(18, blob.size)
    return runCatching {
        val cipher = aesGcm(key, iv)
        cipher.updateAAD(aad)
        cipher.doFinal(ctAndTag)
    }.getOrNull()
}

internal fun detectImageMime(bytes: ByteArray): String? = when {
    bytes.size >= 3 &&
        (bytes[0].toInt() and 0xFF) == 0xFF &&
        (bytes[1].toInt() and 0xFF) == 0xD8 &&
        (bytes[2].toInt() and 0xFF) == 0xFF -> "image/jpeg"
    bytes.size >= 4 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() -> "image/gif"
    bytes.size >= 4 &&
        (bytes[0].toInt() and 0xFF) == 0x89 &&
        bytes[1] == 'P'.code.toByte() &&
        bytes[2] == 'N'.code.toByte() &&
        bytes[3] == 'G'.code.toByte() -> "image/png"
    bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte() -> "image/webp"
    else -> null
}
