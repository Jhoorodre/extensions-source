package eu.kanade.tachiyomi.extension.pt.sakuramangas

internal const val CHAPTER_READ_PATH = "/dist/sakura/models/capitulo/__xtron__capitulos__read.php"
internal const val DEFAULT_TOUCH_PRIMARY = true
internal const val ACCEPT_BINARY_PAGE = "application/octet-stream"
internal const val ACCEPT_OPEN_IMAGE = "image/webp,image/svg+xml,image/*,*/*;q=0.7"
internal const val CAPTCHA_COOLDOWN_CHAPTERS = 5

private const val NORMAL_READ_SPACING_MS = 3_000L
private const val CAPTCHA_COOLDOWN_SPACING_MS = 6_500L
private const val JITTER_MIN_MS = 200L
private const val JITTER_SPAN_MS = 1_000L

private val MOBILE_UA_REGEX = Regex("mobile|iphone|ipod|ipad|android", RegexOption.IGNORE_CASE)
private val HTML_BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")

internal fun isChapterReadEndpoint(encodedPath: String): Boolean = encodedPath.endsWith(CHAPTER_READ_PATH)

internal fun isTouchPrimaryUserAgent(userAgent: String): Boolean = MOBILE_UA_REGEX.containsMatchIn(userAgent)

internal fun pageAcceptHeader(encrypted: Boolean): String = if (encrypted) ACCEPT_BINARY_PAGE else ACCEPT_OPEN_IMAGE

internal fun computeChapterReadWaitMillis(
    elapsedMillis: Long?,
    cooldownChaptersLeft: Int,
    randomFraction: Double,
): Long {
    if (elapsedMillis == null) return 0L
    val baseSpacing = if (cooldownChaptersLeft > 0) CAPTCHA_COOLDOWN_SPACING_MS else NORMAL_READ_SPACING_MS
    val jitter = JITTER_MIN_MS + (randomFraction.coerceIn(0.0, 1.0) * JITTER_SPAN_MS).toLong()
    return (baseSpacing + jitter - elapsedMillis).coerceAtLeast(0L)
}

internal fun sanitizeServerMessage(raw: String?, maxLen: Int = 200): String {
    if (raw.isNullOrBlank()) return ""
    return raw
        .replace(HTML_BR_REGEX, " ")
        .replace(HTML_TAG_REGEX, "")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
        .take(maxLen)
}
