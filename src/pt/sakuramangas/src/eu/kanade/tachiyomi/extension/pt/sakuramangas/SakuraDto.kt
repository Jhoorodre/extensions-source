package eu.kanade.tachiyomi.extension.pt.sakuramangas

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val LEGACY_IMAGE_PATH = "/imagens/"
private const val PREFERRED_IMAGE_PATH = "/imagens%2F"

@Serializable
class EncryptedPayloadDto(
    val payload: String? = null,
)

@Serializable
class EncryptedMangaDto(
    @SerialName("_enc") val enc: String? = null,
    val success: Boolean? = null,
)

@Serializable
class CatalogResponseDto(
    val data: List<CatalogItemDto> = emptyList(),
    val hasMore: Boolean = false,
)

@Serializable
class CatalogItemDto(
    val id: Int,
    @SerialName("titulo") val mangaTitle: String,
    @SerialName("url_slug") val slug: String,
    val status: String? = null,
)

@Serializable
class MangaInfoDto(
    @SerialName("titulo") val mangaTitle: String,
    @SerialName("url") val slug: String? = null,
    @SerialName("autor") val mangaAuthor: String? = null,
    @SerialName("sinopse") val synopsis: String? = null,
    val tags: List<String> = emptyList(),
    @SerialName("demografia") val demography: String? = null,
    @SerialName("status") val mangaStatus: String? = null,
)

@Serializable
class ChaptersPageDto(
    @SerialName("has_more") val hasMore: Boolean = false,
    val data: List<ChapterGroupDto> = emptyList(),
)

@Serializable
class ChapterGroupDto(
    @SerialName("numero") val number: JsonPrimitive? = null,
    @SerialName("data_timestamp") val timestamp: Long = 0L,
    @SerialName("versoes") val versions: List<ChapterVersionDto> = emptyList(),
)

@Serializable
class ChapterVersionDto(
    val id: Long,
    @SerialName("titulo") val chapterTitle: String? = null,
    val timestamp: Long = 0L,
    val url: String,
    val scans: List<ScanDto> = emptyList(),
    @SerialName("is_parent") val isParent: Boolean = false,
)

@Serializable
class ScanDto(
    @SerialName("nome") val scanName: String,
)

@Serializable
class HydraChallengeDto(
    val surface: String,
    val algorithm: String,
    val workerFile: String,
    val kaguyaWorker: String? = null,
)

@Serializable
class PolyAuthDto(
    val version: Int = 0,
    val headers: List<List<String>> = emptyList(),
)

@Serializable
class KumoSealDto(
    val headers: List<List<String>>,
)

@Serializable
class ClientSignalDto(
    val cid: Long,
    val ts: Long,
    val forceCaptcha: Boolean,
    val reason: String,
    val count: Int,
    val touchPrimary: Boolean,
)

@Serializable
class ChapterReadResponseDto(
    val status: String = "",
    val message: String? = null,
    val data: ChapterReadDataDto? = null,
    val encryptedEphemeralKey: String? = null,
    val encryptedImageKey: String? = null,
    val encryptedUrls: String? = null,
    val encryptedPayloadKey: String? = null,
    val encryptedPayload: String? = null,
) {
    fun payload(): ChapterReadDataDto = data ?: ChapterReadDataDto(
        encryptedEphemeralKey = encryptedEphemeralKey,
        encryptedImageKey = encryptedImageKey,
        encryptedUrls = encryptedUrls,
        encryptedPayloadKey = encryptedPayloadKey,
        encryptedPayload = encryptedPayload,
    )
}

@Serializable
class ChapterReadDataDto(
    val encryptedEphemeralKey: String? = null,
    val encryptedImageKey: String? = null,
    val encryptedUrls: String? = null,
    val encryptedPayloadKey: String? = null,
    val encryptedPayload: String? = null,
)

@Serializable
class CaptchaChallengePayloadDto(
    val i: String = "",
    val s: String = "",
    val h: List<List<Int>> = emptyList(),
    val p: List<List<Int>> = emptyList(),
    val l: Int = 0,
    val t: String = "",
    val k: String = "",
    val w: Int = 2000,
)

@Serializable
class CaptchaVerifyPayloadDto(
    val links: List<List<List<Int>>>,
    val renderedAt: Long,
    val submittedAt: Long,
)

@Serializable
class CaptchaSealBridgeResultDto(
    val ok: Boolean = false,
    val captchaInner: String? = null,
    val signalInner: String? = null,
)

@Serializable
class PageManifestDto(
    val base: String = "",
    val pages: Int = 0,
    val pad: Int = 3,
    val mode: Int = 0,
    val ext: String? = null,
    val gifExt: String? = null,
    val gifPages: List<Int> = emptyList(),
    val aesKey: String? = null,
)

@Serializable
class HydraBridgeResultDto(
    val ok: Boolean = false,
    val proof: String? = null,
    val signalInner: String? = null,
    val probe: String? = null,
)

@Serializable
class ManifestBridgeResultDto(
    val ok: Boolean = false,
    val manifestJson: String? = null,
)

internal class ParsedChapter(
    val url: String,
    val name: String,
    val chapterNumber: Float,
    val dateUpload: Long,
    val scanlator: String?,
)

internal class PageEntry(
    val pageNumber: Int,
    val url: String,
    val encrypted: Boolean,
)

internal fun normalizeSlug(raw: String): String = raw.trim().removePrefix("../").trim('/').removePrefix("obras/").trim('/')

internal fun normalizeChapterPath(rawUrl: String): String {
    val clean = rawUrl.trim().trimEnd('/')
    return if (clean.startsWith("/")) clean else "/$clean"
}

internal fun coverUrl(baseUrl: String, slug: String): String = "$baseUrl/obras/${normalizeSlug(slug)}/thumb_256.jpg"

internal fun parseStatus(status: String?): Int = when (status?.trim()?.lowercase()) {
    "em andamento", "em lançamento", "em lancamento" -> SManga.ONGOING
    "concluído", "concluido", "finalizado", "completo" -> SManga.COMPLETED
    "hiato", "em hiato" -> SManga.ON_HIATUS
    "cancelado", "dropado" -> SManga.CANCELLED
    else -> SManga.UNKNOWN
}

internal fun PolyAuthDto.toHeaderMap(): Map<String, String> = buildMap {
    if (version != 4) return@buildMap
    headers.forEach { pair ->
        if (pair.size == 2) put(pair[0], pair[1])
    }
}

internal fun flattenChapters(groups: List<ChapterGroupDto>): List<ParsedChapter> = buildList {
    for (group in groups) {
        val numText = group.number?.contentOrNull?.trim().orEmpty()
            .takeUnless { it.equals("null", ignoreCase = true) }
            .orEmpty()
        val numFloat = numText.replace(',', '.').toFloatOrNull() ?: -1f
        val versions = group.versions
        for (version in versions) {
            val baseLabel = when {
                numFloat >= 0f -> "Cap. $numText"
                numText.isNotEmpty() -> numText
                else -> "Capítulo"
            }
            val titlePart = version.chapterTitle?.trim().orEmpty()
            val fullName = if (titlePart.isNotEmpty()) "$baseLabel - $titlePart" else baseLabel
            val scans = version.scans.mapNotNull { it.scanName.trim().takeIf(String::isNotEmpty) }
                .distinct()
                .joinToString(", ")
                .ifEmpty { null }
            val ts = if (version.timestamp > 0L) version.timestamp else group.timestamp
            add(
                ParsedChapter(
                    url = normalizeChapterPath(version.url),
                    name = fullName,
                    chapterNumber = numFloat,
                    dateUpload = if (ts > 0L) ts * 1000L else 0L,
                    scanlator = scans,
                ),
            )
        }
    }
}

internal fun preferredImageRouteUrl(url: HttpUrl): String {
    if (!url.encodedPath.startsWith(LEGACY_IMAGE_PATH)) return url.toString()
    return url.toString().replaceFirst(LEGACY_IMAGE_PATH, PREFERRED_IMAGE_PATH)
}

internal fun buildPageEntries(manifest: PageManifestDto, chapterPageUrl: String): List<PageEntry> {
    if (manifest.pages <= 0 || manifest.base.isBlank()) return emptyList()
    val gifSet = manifest.gifPages.toSet()
    val pad = manifest.pad.coerceAtLeast(1)
    val defaultExt = manifest.ext?.takeIf(String::isNotBlank) ?: ".jpg"
    val gifExt = manifest.gifExt?.takeIf(String::isNotBlank) ?: ".gif"
    val baseHttpUrl = chapterPageUrl.toHttpUrl()

    return (1..manifest.pages).mapNotNull { page ->
        val isGif = page in gifSet
        val ext = when {
            isGif -> gifExt
            manifest.mode == 1 -> ".bin"
            else -> defaultExt
        }
        val fileName = page.toString().padStart(pad, '0') + ext
        val resolved = baseHttpUrl.resolve("${manifest.base}$fileName") ?: return@mapNotNull null
        PageEntry(
            pageNumber = page,
            url = preferredImageRouteUrl(resolved),
            encrypted = !isGif && manifest.mode == 1,
        )
    }
}

internal fun CatalogItemDto.toSManga(baseUrl: String): SManga = SManga.create().apply {
    val cleanSlug = normalizeSlug(slug)
    url = "/obras/$cleanSlug/"
    title = mangaTitle
    thumbnail_url = coverUrl(baseUrl, cleanSlug)
    status = parseStatus(this@toSManga.status)
}

internal fun MangaInfoDto.toSManga(baseUrl: String, fallbackSlug: String, mangaId: String): SManga = SManga.create().apply {
    val cleanSlug = normalizeSlug(slug?.takeIf(String::isNotBlank) ?: fallbackSlug)
    url = "/obras/$cleanSlug/"
    title = mangaTitle
    author = mangaAuthor?.takeIf(String::isNotBlank)
    description = synopsis?.takeIf(String::isNotBlank)
    status = parseStatus(mangaStatus)
    genre = buildList {
        demography?.trim()?.takeIf(String::isNotEmpty)?.let { add(it.replaceFirstChar(Char::uppercase)) }
        addAll(tags)
    }.distinct().joinToString(", ").takeIf(String::isNotEmpty)
    thumbnail_url = coverUrl(baseUrl, cleanSlug)
}

internal fun ParsedChapter.toSChapter(): SChapter = SChapter.create().apply {
    url = this@toSChapter.url
    name = this@toSChapter.name
    chapter_number = this@toSChapter.chapterNumber
    date_upload = this@toSChapter.dateUpload
    scanlator = this@toSChapter.scanlator
}

@Serializable
class HomeLatestItemDto(
    @SerialName("titulo") val title: String = "",
    @SerialName("url_manga") val mangaUrl: String = "",
    @SerialName("thumb") val thumb: String? = null,
)

@Serializable
class HomeMostReadResponseDto(
    @SerialName("status") val status: String = "",
    @SerialName("data") val data: List<HomeMostReadItemDto> = emptyList(),
)

@Serializable
class HomeMostReadItemDto(
    @SerialName("rank") val rank: Int = 0,
    @SerialName("titulo") val title: String = "",
    @SerialName("url") val mangaUrl: String = "",
    @SerialName("thumb") val thumb: String? = null,
)

internal fun resolveThumbUrl(baseUrl: String, thumb: String?, slug: String): String {
    val clean = thumb?.trim().orEmpty()
    val root = baseUrl.trimEnd('/')
    return when {
        clean.startsWith("http://") || clean.startsWith("https://") -> clean
        clean.startsWith("//") -> "https:$clean"
        clean.isEmpty() -> coverUrl(root, slug)
        clean.startsWith("../obras/") -> "$root/${clean.removePrefix("../")}"
        clean.startsWith("../") -> "$root/obras/${clean.removePrefix("../")}"
        clean.startsWith("/") -> "$root$clean"
        else -> "$root/$clean"
    }
}

internal class HomeMangaEntry(
    val url: String,
    val title: String,
    val thumbnailUrl: String,
)

internal fun HomeLatestItemDto.toHomeEntry(baseUrl: String): HomeMangaEntry {
    val slug = normalizeSlug(mangaUrl)
    return HomeMangaEntry(
        url = "/obras/$slug/",
        title = title.trim(),
        thumbnailUrl = resolveThumbUrl(baseUrl, thumb, slug),
    )
}

internal fun HomeMostReadItemDto.toHomeEntry(baseUrl: String): HomeMangaEntry {
    val slug = normalizeSlug(mangaUrl)
    return HomeMangaEntry(
        url = "/obras/$slug/",
        title = title.trim(),
        thumbnailUrl = resolveThumbUrl(baseUrl, thumb, slug),
    )
}

internal fun HomeLatestItemDto.toSManga(baseUrl: String): SManga = toHomeEntry(baseUrl).let { entry ->
    SManga.create().apply {
        url = entry.url
        title = entry.title
        thumbnail_url = entry.thumbnailUrl
    }
}

internal fun HomeMostReadItemDto.toSManga(baseUrl: String): SManga = toHomeEntry(baseUrl).let { entry ->
    SManga.create().apply {
        url = entry.url
        title = entry.title
        thumbnail_url = entry.thumbnailUrl
    }
}
