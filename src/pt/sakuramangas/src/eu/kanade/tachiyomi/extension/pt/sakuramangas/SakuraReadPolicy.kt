package eu.kanade.tachiyomi.extension.pt.sakuramangas

internal const val CHAPTER_READ_PATH = "/dist/sakura/models/capitulo/__xtron__capitulos__read.php"

private val MOBILE_UA_REGEX = Regex("mobile|iphone|ipod|ipad|android", RegexOption.IGNORE_CASE)
private val HTML_BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val HTML_TAG_REGEX = Regex("<[^>]+>")
private val MULTI_SPACE_REGEX = Regex("\\s+")

internal fun isChapterReadEndpoint(encodedPath: String): Boolean = encodedPath.endsWith(CHAPTER_READ_PATH)

internal fun isTouchPrimaryUserAgent(userAgent: String): Boolean = MOBILE_UA_REGEX.containsMatchIn(userAgent)

internal fun sanitizeServerMessage(raw: String?, maxLen: Int = 200): String {
    if (raw.isNullOrBlank()) return ""
    return raw
        .replace(HTML_BR_REGEX, " ")
        .replace(HTML_TAG_REGEX, "")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
        .take(maxLen)
}
