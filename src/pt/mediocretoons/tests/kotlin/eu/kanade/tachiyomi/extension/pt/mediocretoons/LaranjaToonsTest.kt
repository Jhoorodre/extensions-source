package eu.kanade.tachiyomi.extension.pt.mediocretoons

import keiyoushi.utils.parseAs
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.File

// The site moved to laranjatoons.com on 2026-11-18. The old hosts still answer with the same data, but the site's
// own app only uses the new ones.
class LaranjaToonsTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun setUp() {
            Injekt.addSingleton(Json { ignoreUnknownKeys = true })
        }
    }

    private val site = "laranjatoons.com"

    private fun id(url: String) = mangaIdFromUrl(url.toHttpUrl(), site)

    @Test
    fun `links from the new site are recognized`() {
        assertEquals(361, id("https://laranjatoons.com/obra/361"))
        assertEquals(361, id("https://www.laranjatoons.com/obra/361"))
        assertEquals(361, id("https://laranjatoons.com/obra/361?utm=x"))
    }

    @Test
    fun `links from the old site are still recognized`() {
        assertEquals(361, id("https://mediocrescan.com/obra/361"))
        assertEquals(361, id("https://www.mediocrescan.com/obra/361"))
    }

    @Test
    fun `other hosts, other pages and broken ids are not manga links`() {
        assertNull(id("https://example.com/obra/361"))
        assertNull(id("https://laranjatoons.com.evil.com/obra/361"))
        assertNull(id("https://evillaranjatoons.com/obra/361"))
        assertNull(id("https://notmediocrescan.com/obra/361"))
        assertNull(id("https://laranjatoons.com/capitulo/361"))
        assertNull(id("https://laranjatoons.com/obra/abc"))
        assertNull(id("https://laranjatoons.com/obra"))
        assertNull(id("https://laranjatoons.com/"))
    }

    @Test
    fun `covers come from the new CDN`() {
        assertEquals("https://cdn.laranjatoons.com/obras/361/a.webp", coverUrl(361, "a.webp"))
        assertNull(coverUrl(361, null))
    }

    @Test
    fun `page lists and images come from the new CDN`() {
        val whole = """{"cap_uuid":"u1","cap_num":1.0,"obr_id":361}""".parseAs<ChapterDetailsDto>()
        val half = """{"cap_uuid":"u2","cap_num":1.5,"obr_id":361}""".parseAs<ChapterDetailsDto>()
        val pages = """[{"ordem":2,"url":"obras/361/b.webp"},{"ordem":1,"url":"obras/361/a.webp"}]""".parseAs<List<PageDto>>()

        assertEquals("https://cdn.laranjatoons.com/obras/361/capitulos/1/u1.json", whole.pageListUrl)
        assertEquals("https://cdn.laranjatoons.com/obras/361/capitulos/1.5/u2.json", half.pageListUrl)
        assertEquals(listOf("https://cdn.laranjatoons.com/obras/361/a.webp", "https://cdn.laranjatoons.com/obras/361/b.webp"), pages.toPageList().map { it.imageUrl })
    }

    // Guards on the source itself, so a later edit cannot bring the old hosts back.
    private val dir = File("src/eu/kanade/tachiyomi/extension/pt/mediocretoons")
    private val sources = dir.listFiles { f -> f.extension == "kt" }.orEmpty().associate { it.name to it.readText() }
    private val gradle = File("build.gradle.kts").readText()

    @Test
    fun `the source declares the new site and no old API or CDN host`() {
        assertTrue("sources found", sources.isNotEmpty())
        assertTrue(gradle.contains("""baseUrl = "https://laranjatoons.com""""))
        assertTrue(sources.values.any { it.contains("""API_URL = "https://api.laranjatoons.com"""") })
        assertTrue(sources.values.any { it.contains("""CDN_URL = "https://cdn.laranjatoons.com"""") })
        assertFalse(sources.values.any { it.contains("back2.mediocrescan.com") || it.contains("cdn.mediocrescan.com") })
    }

    @Test
    fun `the old site host appears only as the recognized legacy host`() {
        val hits = sources.filterValues { it.contains("mediocrescan.com") }.keys
        assertEquals(setOf("MediocreToons.kt"), hits)
        assertEquals(1, Regex("mediocrescan\\.com").findAll(sources.getValue("MediocreToons.kt")).count())
    }

    @Test
    fun emptyChaptersHaveNoManifest() {
        for (fields in listOf("", ""","cap_uuid":null""", ""","cap_uuid":"" """)) {
            val chapter = """{"cap_num":3,"obr_id":1$fields}""".parseAs<ChapterDetailsDto>()
            assertNull(chapter.pageListUrl)
        }
    }

    @Test
    fun imagePathsAreResolvedOnlyOnce() {
        val pages = """[{"ordem":1,"url":"/obras/a.webp"},{"ordem":2,"url":"https://cdn.laranjatoons.com/obras/b.webp"},
            {"ordem":3,"url":"  "} ]""".parseAs<List<PageDto>>()
        assertEquals(listOf("https://cdn.laranjatoons.com/obras/a.webp", "https://cdn.laranjatoons.com/obras/b.webp"), pages.toPageList().map { it.imageUrl })
    }

    @Test
    fun unavailableChaptersDoNotHideServerFailures() {
        for (code in listOf(204, 403, 404, 410)) assertTrue(isUnavailableChapter(code))
        for (code in listOf(200, 401, 429, 500)) assertFalse(isUnavailableChapter(code))
    }
}
