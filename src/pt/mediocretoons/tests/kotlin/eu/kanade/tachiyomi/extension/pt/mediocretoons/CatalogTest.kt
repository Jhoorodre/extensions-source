package eu.kanade.tachiyomi.extension.pt.mediocretoons

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.BeforeClass
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton

class CatalogTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun setUp() {
            Injekt.addSingleton(Json { ignoreUnknownKeys = true })
        }
    }

    @Test
    fun chapterLabels() {
        fun label(flags: String) = """{"cap_id":1,"cap_nome":"2","cap_num":2$flags}""".parseAs<MangaDetailsDto.ChapterDto>()
        assertEquals("2", label("").displayName(false))
        assertEquals("2", label(""","cap_ia":false""").displayName(false))
        assertEquals("2 [IA]", label(""","cap_ia":true""").displayName(false))
        assertEquals("2 [IA]", label(""","cap_ia":false""").displayName(true))
        assertEquals("2 [IA]", label(""","cap_ia":true""").displayName(true))
    }

    @Test
    fun formatsAndSorting() {
        val format = FormatFilter()
        val sort = SortFilter()
        fun values(filter: UriPartFilter) = filter.values.indices.associate { filter.state = it; filter.values[it] to filter.selected }
        val formats = values(format)
        assertEquals("50005", formats["Comic 2 (IA)"])
        assertEquals("50004", formats["Shoujo 2 (IA)"])
        assertEquals("13", formats["Mangá"])
        assertEquals("1", formats["Inglês"])
        assertEquals(setOf("populares", "criada_em_desc", "rating_desc", "nome_asc", "nome_desc", "capitulos_desc"), values(sort).values.toSet())
    }

    @Test
    fun combinedSearch() {
        val tags = TagFilter("""[{"id":2,"nome":"Ação"},{"id":584,"nome":"action"}]""".parseAs())
        tags.state.forEach { it.state = true }
        val statuses = StatusFilter()
        statuses.state[0].state = true
        statuses.state[2].state = true
        val filters = FilterList(tags, statuses, MinChapters().apply { state = " 2 " }, MaxChapters().apply { state = "40" }, HideAdult().apply { state = true })
        val url = filters.searchUrl(2, "A & B")
        assertEquals("2,584", url.queryParameter("tags"))
        assertEquals("1,3", url.queryParameter("status"))
        assertEquals("2", url.queryParameter("minCapitulos"))
        assertEquals("40", url.queryParameter("maxCapitulos"))
        assertEquals("1", url.queryParameter("ocultar_adulto"))
        assertEquals("A & B", url.queryParameter("string"))
        assertEquals("2", url.queryParameter("pagina"))
    }

    @Test
    fun defaultsAndInvalidLimits() {
        val url = FilterList(FormatFilter(), SortFilter(), StatusFilter(), MinChapters().apply { state = "-1" }, MaxChapters().apply { state = "abc" }, HideAdult()).searchUrl(1, "")
        assertEquals("1,4,5,8,9,13", url.queryParameter("formato"))
        assertEquals("populares", url.queryParameter("ordenarPor"))
        for (name in listOf("tags", "status", "string", "minCapitulos", "maxCapitulos", "ocultar_adulto")) assertNull(url.queryParameter(name))
    }

    @Test
    fun siteListsUseTheirOwnRoutes() {
        val list = LibraryFilter()
        val filters = FilterList(list, SortFilter())
        assertEquals("/obras/buscar", filters.searchUrl(1, "").encodedPath)
        list.state = 1
        val favorites = filters.searchUrl(2, "A & B")
        assertEquals("/favorites", favorites.encodedPath)
        assertEquals("A & B", favorites.queryParameter("busca"))
        assertEquals("2", favorites.queryParameter("pagina"))
        assertNull(favorites.queryParameter("ordenarPor"))
        list.state = 2
        val history = filters.searchUrl(1, "Pico")
        assertEquals("/readings/continue/all", history.encodedPath)
        assertEquals("Pico", history.queryParameter("q"))
        for (id in 1..5) {
            list.state = id + 2
            assertEquals("/readings/by-status/$id", filters.searchUrl(1, "").encodedPath)
        }
    }

    @Test
    fun siteProgressUsesOnlyReadChaptersOfThisWork() {
        val manga = """{"obr_id":1,"obr_nome":"Teste","favoritada":true,"status_leitura":4,
            "capitulos":[{"cap_id":10,"cap_nome":"1","cap_num":1},{"cap_id":12,"cap_nome":"3","cap_num":3},
            {"cap_id":11,"cap_nome":"2.5","cap_num":2.5,"cap_ia":true}]}""".parseAs<MangaDetailsDto>()
        val description = manga.descriptionMarkdown(setOf(11, 10, 99))!!
        assertEquals(true, description.contains("Dropado"))
        assertEquals(true, description.contains("Favorita"))
        assertEquals(true, description.contains("2.5"))
        assertEquals(false, manga.descriptionMarkdown(setOf(99))!!.contains("Último"))
    }
}
