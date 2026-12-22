package eu.kanade.tachiyomi.extension.pt.sakuramangas

import keiyoushi.utils.parseAs
import org.jsoup.nodes.Document
import java.util.Base64

// `K1:` values: base64url(6 byte header + shuffled(text + adler32)), keyed by constants of the reader bundle.
private const val KUMO_KEY = "eZ3Qq73yg2jzt4YHZXnDBDeHyJjPf39g"
private val KUMO_SALT = intArrayOf(171, 205, 183, 163, 197, 241, 27, 167)
private val K1_REGEX = Regex("""K1:[A-Za-z0-9_-]+""")
private val HEADER_NAME_REGEX = Regex("""[!#$%&'*+\-.^_`|~0-9A-Za-z]{1,256}""")
private val HEADER_VALUE_REGEX = Regex("""[\x20-\x7e]{1,256}""")

private class Jsf32(seed: ByteArray) {
    private val s = uintArrayOf(0xA341316Cu, 0xC8013EA4u, 0xAD90777Du, 0x7E95761Eu)

    init {
        seed.forEachIndexed { i, b ->
            val lane = i and 3
            s[lane] = (s[lane] + (b.toInt() and 0xFF).toUInt() + i.toUInt()).rotateLeft(11) xor s[(lane + 1) and 3]
        }
        repeat(24) { next() }
    }

    fun next(): UInt {
        val e = s[0] - s[1].rotateLeft(27)
        s[0] = s[1] xor s[2].rotateLeft(17)
        s[1] = s[2] + s[3]
        s[2] = s[3] + e
        s[3] = e + s[0]
        return s[3]
    }
}

private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

private fun adler(data: ByteArray, size: Int, seed: UInt): Int {
    var a = (seed and 0xFFFFu).toInt() % 65521
    var b = (seed shr 16).toInt() % 65521
    for (i in 0 until size) {
        a = (a + (data[i].toInt() and 0xFF)) % 65521
        b = (b + a) % 65521
    }
    return (b shl 16) or a
}

internal fun decodeK1(encoded: String?): String? {
    if (encoded == null || encoded.length !in 19..65539 || !K1_REGEX.matches(encoded)) return null
    val raw = runCatching { Base64.getUrlDecoder().decode(encoded.substring(3)) }.getOrNull() ?: return null
    if (raw.size <= 11) return null

    val random = Jsf32(KUMO_KEY.toByteArray() + 0 + raw.copyOfRange(0, 6))
    val data = raw.copyOfRange(6, raw.size)
    val size = data.size
    val seed = random.next()
    var step = 1 + (random.next() % (size - 1).toUInt()).toInt()
    while (gcd(step, size) != 1) step = 1 + step % (size - 1)
    val start = (random.next() % size.toUInt()).toInt()

    var link = (seed shr 8).toInt() and 0xFF
    val out = ByteArray(size)
    for (i in 0 until size) {
        val word = random.next().toInt()
        val c = data[((start + i.toLong() * step) % size).toInt()].toInt() and 0xFF
        val v = (((c - link) and 0xFF) * KUMO_SALT[(word ushr 11) and 7]) and 0xFF
        val r = (word ushr 8) and 7
        out[i] = (((v ushr r) or (v shl (8 - r))) xor word).toByte()
        link = (c xor (word ushr 16)) and 0xFF
    }

    val textSize = size - 4
    var expected = 0
    for (i in textSize until size) expected = (expected shl 8) or (out[i].toInt() and 0xFF)
    if (adler(out, textSize, seed) != expected) return null
    return String(out, 0, textSize, Charsets.ISO_8859_1)
}

// The value comes from remote HTML: names and values go through the reader's own filters.
internal fun kumoHeaders(encoded: String?): Map<String, String>? {
    val pairs = decodeK1(encoded)?.let { runCatching { it.parseAs<KumoSealDto>() }.getOrNull() }?.headers ?: return null
    if (pairs.size !in 1..64 || pairs.any { it.size != 2 }) return null
    if (pairs.map { it[0].lowercase() }.toSet().size != pairs.size) return null
    if (pairs.any { !HEADER_NAME_REGEX.matches(it[0]) || !HEADER_VALUE_REGEX.matches(it[1]) }) return null
    return pairs.associate { it[0] to it[1] }
}

// `capitulo.v706w` replaced the `poly-auth` meta with `kumo-seal`.
internal fun readerImageHeaders(doc: Document): Map<String, String>? {
    val kumo = doc.selectFirst("meta[name=kumo-seal]")?.attr("content")
    if (kumo != null) return kumoHeaders(kumo)
    val poly = doc.selectFirst("meta[name=poly-auth]")?.attr("content")
    return decodeV4(poly)?.parseAs<PolyAuthDto>()?.toHeaderMap().orEmpty()
}
