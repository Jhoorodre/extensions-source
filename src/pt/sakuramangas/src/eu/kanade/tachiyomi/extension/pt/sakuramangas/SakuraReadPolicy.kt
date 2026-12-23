package eu.kanade.tachiyomi.extension.pt.sakuramangas

internal const val CHAPTER_READ_PATH = "/dist/sakura/models/capitulo/__xtron__capitulos__read.php"
internal const val CHAPTER_INFO_PATH = "/dist/sakura/models/capitulo/__xtron__capitulos__info.php"
internal const val WORKER_BASE_WORKERS = "/dist/sakura/workers/"
internal const val WORKER_BASE_LEGACY = "/dist/sakura/"
internal const val DEFAULT_TOUCH_PRIMARY = true
internal const val ACCEPT_BINARY_PAGE = "application/octet-stream"
internal const val ACCEPT_OPEN_IMAGE = "image/webp,image/svg+xml,image/*,*/*;q=0.7"

internal const val HOURLY_READ_BUDGET = 85

// The site locks the IP on the 31st chapter opened within 15 minutes.
internal const val QUARTER_HOUR_READ_BUDGET = 24
internal const val RATE_LIMIT_BREAKER_MS = 90_000L

private const val ONE_HOUR_WINDOW_MS = 3_600_000L
private const val QUARTER_HOUR_WINDOW_MS = 900_000L
private const val NORMAL_READ_SPACING_MS = 3_000L
private const val SOFT_BUDGET_THRESHOLD = 60
private const val SOFT_BUDGET_SPACING_MS = 6_000L
private const val HIGH_BUDGET_THRESHOLD = 75
private const val HIGH_BUDGET_SPACING_MS = 10_000L
private const val JITTER_MIN_MS = 200L
private const val JITTER_SPAN_MS = 1_000L

private val RELEASE_TIME_REGEX = Regex("""(\d{1,2}):(\d{2})\s*GMT-3""")
private const val ONE_DAY_MS = 86_400_000L
private const val GMT3_OFFSET_MS = 10_800_000L
private const val MAX_LOCK_MS = 21_600_000L
private const val RELEASE_MARGIN_MS = 60_000L

private val MOBILE_UA_REGEX = Regex("mobile|iphone|ipod|ipad|android", RegexOption.IGNORE_CASE)
private val HTML_BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")

internal enum class ReadPreflightResult {
    ALLOWED,
    CIRCUIT_OPEN,
    HOURLY_BUDGET_REACHED,
    QUARTER_HOUR_BUDGET_REACHED,
}

internal fun isChapterReadEndpoint(encodedPath: String): Boolean = encodedPath.endsWith(CHAPTER_READ_PATH)

internal fun workerBaseCandidates(preferred: String): List<String> = if (preferred == WORKER_BASE_LEGACY) {
    listOf(WORKER_BASE_LEGACY, WORKER_BASE_WORKERS)
} else {
    listOf(WORKER_BASE_WORKERS, WORKER_BASE_LEGACY)
}

internal fun isValidWorkerScript(code: Int, contentType: String?, body: String): Boolean {
    if (code != 200 || body.isBlank()) return false
    if (contentType != null && contentType.contains("html", ignoreCase = true)) return false
    val trimmed = body.trimStart()
    return !trimmed.startsWith("<")
}

internal fun isTouchPrimaryUserAgent(userAgent: String): Boolean = MOBILE_UA_REGEX.containsMatchIn(userAgent)

internal fun pageAcceptHeader(encrypted: Boolean): String = if (encrypted) ACCEPT_BINARY_PAGE else ACCEPT_OPEN_IMAGE

internal fun captchaCooldownProfile(recentCaptchasInHour: Int): Pair<Long, Int> = when {
    recentCaptchasInHour <= 2 -> 6_500L to 5
    recentCaptchasInHour <= 4 -> 11_000L to 8
    else -> 20_000L to 10
}

internal fun effectiveBaseSpacingMillis(
    hourlyReads: Int,
    cooldownRemaining: Int,
    cooldownBaseSpacingMs: Long,
): Long {
    val budgetSpacing = when {
        hourlyReads >= HIGH_BUDGET_THRESHOLD -> HIGH_BUDGET_SPACING_MS
        hourlyReads >= SOFT_BUDGET_THRESHOLD -> SOFT_BUDGET_SPACING_MS
        else -> NORMAL_READ_SPACING_MS
    }
    val cooldownSpacing = if (cooldownRemaining > 0) cooldownBaseSpacingMs else NORMAL_READ_SPACING_MS
    return maxOf(NORMAL_READ_SPACING_MS, budgetSpacing, cooldownSpacing)
}

internal class SakuraReadGuard {
    private val readTimestampsMs = ArrayDeque<Long>()
    private val captchaTimestampsMs = ArrayDeque<Long>()
    private var lastReadMs: Long? = null
    private var cooldownRemaining: Int = 0
    private var cooldownBaseSpacingMs: Long = NORMAL_READ_SPACING_MS
    private var rateLimitUntilMs: Long = 0L

    fun preflight(nowMs: Long): ReadPreflightResult {
        prune(nowMs)
        if (nowMs < rateLimitUntilMs) return ReadPreflightResult.CIRCUIT_OPEN
        if (readTimestampsMs.size >= HOURLY_READ_BUDGET) return ReadPreflightResult.HOURLY_BUDGET_REACHED
        if (countWithin(readTimestampsMs, nowMs, QUARTER_HOUR_WINDOW_MS) >= QUARTER_HOUR_READ_BUDGET) {
            return ReadPreflightResult.QUARTER_HOUR_BUDGET_REACHED
        }
        return ReadPreflightResult.ALLOWED
    }

    fun nextWaitMillis(nowMs: Long, randomFraction: Double): Long {
        prune(nowMs)
        val last = lastReadMs ?: return 0L
        val elapsed = (nowMs - last).coerceAtLeast(0L)
        val baseSpacing = effectiveBaseSpacingMillis(
            hourlyReads = readTimestampsMs.size,
            cooldownRemaining = cooldownRemaining,
            cooldownBaseSpacingMs = cooldownBaseSpacingMs,
        )
        val jitter = JITTER_MIN_MS + (randomFraction.coerceIn(0.0, 1.0) * JITTER_SPAN_MS).toLong()
        return (baseSpacing + jitter - elapsed).coerceAtLeast(0L)
    }

    fun recordReadAttempt(nowMs: Long) {
        prune(nowMs)
        lastReadMs = nowMs
        readTimestampsMs.addLast(nowMs)
        if (cooldownRemaining > 0) {
            cooldownRemaining--
            if (cooldownRemaining == 0) {
                cooldownBaseSpacingMs = NORMAL_READ_SPACING_MS
            }
        }
    }

    fun recordCaptcha(nowMs: Long): Pair<Long, Int> {
        prune(nowMs)
        captchaTimestampsMs.addLast(nowMs)
        val (spacingMs, chapters) = captchaCooldownProfile(captchaTimestampsMs.size)
        cooldownBaseSpacingMs = maxOf(cooldownBaseSpacingMs, spacingMs)
        cooldownRemaining = maxOf(cooldownRemaining, chapters)
        return cooldownBaseSpacingMs to cooldownRemaining
    }

    fun recordRateLimit(nowMs: Long, waitMs: Long = RATE_LIMIT_BREAKER_MS) {
        prune(nowMs)
        rateLimitUntilMs = nowMs + waitMs
    }

    fun recentReadsInHour(nowMs: Long): Int {
        prune(nowMs)
        return readTimestampsMs.size
    }

    fun recentCaptchasInHour(nowMs: Long): Int {
        prune(nowMs)
        return captchaTimestampsMs.size
    }

    private fun prune(nowMs: Long) {
        val hourCutoff = nowMs - ONE_HOUR_WINDOW_MS
        while (readTimestampsMs.isNotEmpty() && readTimestampsMs.first() <= hourCutoff) {
            readTimestampsMs.removeFirst()
        }
        while (captchaTimestampsMs.isNotEmpty() && captchaTimestampsMs.first() <= hourCutoff) {
            captchaTimestampsMs.removeFirst()
        }
    }

    private fun countWithin(queue: ArrayDeque<Long>, nowMs: Long, windowMs: Long): Int {
        val cutoff = nowMs - windowMs
        var count = 0
        for (ts in queue) {
            if (ts > cutoff) count++
        }
        return count
    }
}

// The message carries only a clock time in GMT-3; locks last up to about 3 hours.
internal fun rateLimitWaitMillis(message: String?, nowEpochMs: Long): Long {
    val (hour, minute) = RELEASE_TIME_REGEX.find(sanitizeServerMessage(message))?.destructured ?: return RATE_LIMIT_BREAKER_MS
    val releaseMs = hour.toLong() * 3_600_000L + minute.toLong() * 60_000L
    val waitMs = (releaseMs - (nowEpochMs - GMT3_OFFSET_MS)).mod(ONE_DAY_MS)
    return if (waitMs > MAX_LOCK_MS) RATE_LIMIT_BREAKER_MS else waitMs + RELEASE_MARGIN_MS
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
