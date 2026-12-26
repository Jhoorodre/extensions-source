package eu.kanade.tachiyomi.extension.pt.mediocretoons

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

private const val CDN_URL = "https://cdn.laranjatoons.com"

internal fun coverUrl(id: Int, image: String?) = image?.let { "$CDN_URL/obras/$id/$it" }

@Serializable
class LoginRequestDto(
    private val email: String,
    private val senha: String,
)

@Serializable
class LoginDto(
    @SerialName("usr_id") val userId: Int,
    val token: String? = null,
)

@Serializable
class ErrorDto(
    val message: String,
)

@Serializable
class MangaListDto(
    private val data: List<MangaDto>,
    private val pagination: PaginationDto,
) {
    fun toMangasPage() = MangasPage(data.map(MangaDto::toSManga), pagination.hasNextPage)

    @Serializable
    class PaginationDto(
        val hasNextPage: Boolean,
    )
}

@Serializable
class MangaDto(
    private val id: Int,
    private val nome: String,
    private val imagem: String? = null,
) {
    fun toSManga() = SManga.create().apply {
        // Same url format as 1.4, so existing library entries and chapters keep matching
        url = "/obra/$id"
        title = nome
        thumbnail_url = coverUrl(id, imagem)
    }
}

@Serializable
class MangaDetailsDto(
    @SerialName("obr_id") private val id: Int,
    @SerialName("obr_nome") private val nome: String,
    @SerialName("obr_imagem") private val imagem: String? = null,
    @SerialName("obr_descricao") private val descricao: String? = null,
    @SerialName("obr_status") private val status: String? = null,
    @SerialName("obr_titulos_alternativos") private val alternativeTitles: JsonElement? = null,
    private val tags: List<TagDto> = emptyList(),
    private val favoritada: Boolean = false,
    @SerialName("status_leitura") private val readingStatus: Int? = null,
    @SerialName("obr_ia") private val aiWork: Boolean = false,
    private val capitulos: List<ChapterDto>,
) {
    fun toSManga(readIds: Set<Int> = emptySet()) = SManga.create().apply {
        url = "/obra/$id"
        title = nome
        thumbnail_url = coverUrl(id, imagem)
        description = descriptionMarkdown(readIds)
        genre = tags.joinToString { it.nome }
        this.status = when (this@MangaDetailsDto.status?.lowercase()) {
            "em_lancamento" -> SManga.ONGOING
            "finalizado" -> SManga.COMPLETED
            "hiato" -> SManga.ON_HIATUS
            "cancelado" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
    }

    fun descriptionMarkdown(readIds: Set<Int> = emptySet()) = MarkdownDescription.Builder()
        .info(if (favoritada) "Favorita no site" else null, readingStatus?.let { readingStatuses.getOrNull(it - 1) })
        .field("Último capítulo lido no site", capitulos.filter { it.id in readIds }.maxOfOrNull { it.num }?.toString()?.removeSuffix(".0"))
        .description(descricao)
        .altTitles(parseAltTitles(alternativeTitles), "Nomes alternativos")
        .build()

    fun toChapterList() = capitulos.map { it.toSChapter(aiWork) }.sortedByDescending(SChapter::chapter_number)

    @Serializable
    class TagDto(
        @SerialName("tag_nome") val nome: String,
    )

    @Serializable
    class ChapterDto(
        @SerialName("cap_id") val id: Int,
        @SerialName("cap_nome") private val nome: String,
        @SerialName("cap_ia") private val aiChapter: Boolean = false,
        @SerialName("cap_num") val num: Float,
        @SerialName("cap_lancado_em") private val lancadoEm: String? = null,
        @SerialName("cap_criado_em") private val criadoEm: String? = null,
    ) {
        fun displayName(aiWork: Boolean) = if (aiWork || aiChapter) "$nome [IA]" else nome

        fun toSChapter(aiWork: Boolean) = SChapter.create().apply {
            url = "/capitulo/$id"
            name = displayName(aiWork)
            chapter_number = num
            date_upload = Instant.tryParse(lancadoEm ?: criadoEm)
        }
    }
}

@Serializable
class ChapterDetailsDto(
    @SerialName("cap_uuid") private val uuid: String? = null,
    @SerialName("cap_num") private val num: Float,
    @SerialName("obr_id") private val mangaId: Int,
) {
    val pageListUrl get() = uuid?.takeIf { it.isNotBlank() }?.let {
        "$CDN_URL/obras/$mangaId/capitulos/${num.toString().removeSuffix(".0")}/$it.json"
    }
}

@Serializable
class PageDto(
    val ordem: Int,
    @SerialName("url") private val path: String,
) {
    val imageUrl get() = path.trim().takeIf { it.isNotEmpty() }?.let {
        if (it.startsWith("https://") || it.startsWith("http://")) it else "$CDN_URL/${it.trimStart('/')}"
    }
}

fun List<PageDto>.toPageList() = sortedBy(PageDto::ordem).mapNotNull(PageDto::imageUrl).mapIndexed { index, url -> Page(index, imageUrl = url) }

// The site often sends the list serialized into a string, sometimes more than once, with "null" as a placeholder.
fun parseAltTitles(element: JsonElement?): List<String> = when (element) {
    is JsonArray -> element.flatMap(::parseAltTitles)
    is JsonPrimitive -> if (element.isString) unwrapTitle(element.content) else emptyList()
    else -> emptyList()
}

private fun unwrapTitle(text: String): List<String> {
    val title = text.trim()
    if (title.isEmpty() || title.equals("null", ignoreCase = true)) return emptyList()
    if (!title.startsWith('[')) return listOf(title)
    return try {
        parseAltTitles(title.parseAs<JsonElement>())
    } catch (_: SerializationException) {
        listOf(title)
    }
}
