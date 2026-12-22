package eu.kanade.tachiyomi.extension.pt.sakuramangas

import org.jsoup.nodes.Document
import java.security.SecureRandom

// `S1.`: the outer layer that replaced `T1.` in `capitulo.v706w`. base64url(iv16 + cipher + tag8).
private val SORA_RANDOM = SecureRandom()

private val READER_BUNDLE_REGEX = Regex("""capitulo\.v(\d+)w\.core\.js""")
private const val FIRST_SORA_BUNDLE = 706

// The reader the page loads decides the format of the whole read: `SR1` means `S1.` envelopes.
internal fun readerWire(doc: Document): String {
    val version = READER_BUNDLE_REGEX.find(doc.outerHtml())?.groupValues?.get(1)?.toIntOrNull() ?: 0
    return if (version >= FIRST_SORA_BUNDLE) "SR1" else "TK1"
}

internal fun sealEnvelope(wire: String, innerLatin1: String, keyLatin1: String, mode: Int, rawChallenge: String): String = if (wire == "SR1") soraSeal(innerLatin1, keyLatin1, mode, rawChallenge) else tsukiSeal(innerLatin1, keyLatin1, mode, rawChallenge)

private fun fmix(value: UInt): UInt {
    var x = value
    x = (x xor (x shr 16)) * 0x7FEB352Du
    x = (x xor (x shr 15)) * 0x846CA68Bu
    return x xor (x shr 16)
}

private fun UIntArray.absorb(b: Int) {
    val u = b.toUInt()
    this[0] = (this[0] xor u).rotateLeft(7) + this[3]
    this[1] = (this[1] + u).rotateLeft(13) xor this[0]
    this[2] = (this[2] xor this[1]).rotateLeft(9) + u
    this[3] = (this[3] + this[2]).rotateLeft(19) xor (u * 0x01010101u)
}

private fun UIntArray.absorb(text: String) {
    text.forEach { absorb(it.code and 0xFF) }
    absorb(0)
}

private fun UIntArray.next(): UInt {
    val (a, b, c, d) = this
    val out = a + b + d
    this[0] = b xor (b shr 9)
    this[1] = c + (c shl 3)
    this[2] = c.rotateLeft(21) + out
    this[3] = d + 1u
    return out
}

private fun soraRun(data: ByteArray, key: String, mode: Int, challenge: String, iv: ByteArray, opening: Boolean): Pair<ByteArray, ByteArray> {
    val acc = uintArrayOf(0x243F6A88u, 0x85A308D3u, 0x13198A2Eu, 0x03707344u)
    acc.absorb("sakura-sora-v1")
    iv.forEach { acc.absorb(it.toInt() and 0xFF) }
    acc.absorb(if (mode == 1) 1 else 0)
    acc.absorb(0xA5)
    acc.absorb(key)
    acc.absorb(challenge)
    val st = uintArrayOf(
        fmix(acc[0] xor acc[2].rotateLeft(11)),
        fmix(acc[1] xor acc[3].rotateLeft(3)),
        fmix(acc[2] xor acc[0].rotateLeft(25)),
        fmix(acc[3] xor acc[1].rotateLeft(17)) or 1u,
    )
    repeat(12) { st.next() }

    val seed = st.next()
    val mult = (((seed.toInt() and 126) shl 1) or 3)
    // Inverse of an odd number modulo 256.
    val inverse = (1..255 step 2).first { (it * mult) and 0xFF == 1 }
    var link = (seed shr 8).toInt() and 0xFF
    var tagA = st.next()
    var tagB = st.next() or 1u

    val out = ByteArray(data.size)
    var word = 0u
    for (i in data.indices) {
        if (i and 1 == 0) word = st.next()
        val half = (word shr (16 * (i and 1))).toInt() and 0xFFFF
        val mask = half and 0xFF
        val turn = (half shr 8) and 7
        val x = data[i].toInt() and 0xFF
        val c: Int
        if (opening) {
            c = x
            val v = (c - link) and 0xFF
            out[i] = ((((v shr turn) or (v shl (8 - turn))) and 0xFF) * inverse xor mask).toByte()
        } else {
            val v = ((x xor mask) * mult) and 0xFF
            c = (((v shl turn) or (v shr (8 - turn))) + link) and 0xFF
            out[i] = c.toByte()
        }
        link = c xor mask
        tagA = tagA * 33u + c.toUInt()
        tagB += tagA xor (tagA shr 15)
    }

    val size = data.size.toUInt()
    val first = fmix(tagA xor size xor tagB.rotateLeft(9))
    val second = fmix(tagB + first + size * 0x9E3779B1u)
    val tag = ByteArray(8) { ((if (it < 4) first else second) shr (8 * (it % 4))).toByte() }
    return out to tag
}

internal fun soraSeal(
    innerLatin1: String,
    keyLatin1: String,
    mode: Int,
    rawChallenge: String,
    iv: ByteArray? = null,
): String {
    val ivBytes = iv ?: ByteArray(16).also { SORA_RANDOM.nextBytes(it) }
    val (cipher, tag) = soraRun(innerLatin1.toByteArray(Charsets.ISO_8859_1), keyLatin1, mode, rawChallenge, ivBytes, opening = false)
    return "S1.${base64UrlEncode(ivBytes + cipher + tag)}"
}

internal fun soraOpen(encoded: String, keyLatin1: String, mode: Int, rawChallenge: String): String? {
    if (!encoded.startsWith("S1.")) return null
    val raw = runCatching { base64UrlDecode(encoded.substring(3)) }.getOrNull() ?: return null
    if (raw.size < 24) return null
    val data = raw.copyOfRange(16, raw.size - 8)
    val (plain, tag) = soraRun(data, keyLatin1, mode, rawChallenge, raw.copyOfRange(0, 16), opening = true)
    if (!tag.contentEquals(raw.copyOfRange(raw.size - 8, raw.size))) return null
    return String(plain, Charsets.ISO_8859_1)
}
