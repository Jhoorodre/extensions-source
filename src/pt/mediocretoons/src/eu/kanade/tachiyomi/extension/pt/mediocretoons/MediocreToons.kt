package eu.kanade.tachiyomi.extension.pt.mediocretoons

import android.text.InputType
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class MediocreToons :
    KeiSource(),
    ConfigurableSource {

    private val apiHost = API_URL.toHttpUrl().host

    private val preferences by getPreferencesLazy()

    private val email get() = preferences.getString(EMAIL_PREF, "")!!

    private val password get() = preferences.getString(PASSWORD_PREF, "")!!

    private val token get() = preferences.getString(TOKEN_PREF, "")!!
    private val userId get() = preferences.getInt(USER_ID_PREF, 0)

    override fun OkHttpClient.Builder.configureClient() = addInterceptor(::authIntercept).rateLimit(permits = 1, period = 2.seconds)

    private fun authIntercept(chain: Interceptor.Chain): Response {
        val request = chain.request()

        if (request.url.host != apiHost || request.url.encodedPath == LOGIN_PATH) {
            return chain.proceed(request)
        }

        val usedToken = loginIfNeeded()
        val response = chain.proceed(request.withToken(usedToken))

        if (response.code != 401) {
            return response
        }

        response.close()
        val renewedToken = loginIfNeeded(rejectedToken = usedToken)

        return chain.proceed(request.withToken(renewedToken))
    }

    private fun Request.withToken(token: String) = newBuilder().header("Authorization", "Bearer $token").build()

    // Concurrent requests wait here, so a token renewed by another thread is reused instead of logging in again
    @Synchronized
    private fun loginIfNeeded(rejectedToken: String? = null): String {
        val current = token
        if (current.isNotEmpty() && current != rejectedToken && userId > 0) return current

        return login()
    }

    private fun login(): String {
        val loginEmail = email
        val loginPassword = password

        if (loginEmail.isEmpty() || loginPassword.isEmpty()) {
            fail(MISSING_CREDENTIALS_ERROR)
        }

        val body = LoginRequestDto(loginEmail.trim(), loginPassword).toJsonRequestBody()
        // repo-rules: allow new-call - the login runs inside the auth interceptor, which cannot suspend
        val response = client.newCall(POST("$API_URL$LOGIN_PATH", headers, body).newBuilder().fetch(Fetch.XHR).build()).execute()

        if (!response.isSuccessful) {
            val message = runCatching { response.parseAs<ErrorDto>().message }.getOrNull()
            fail(if (message.isNullOrBlank()) LOGIN_FAILED_ERROR else "$LOGIN_FAILED_ERROR Resposta do site: $message")
        }

        val session = try {
            response.parseAs<LoginDto>()
        } catch (e: SerializationException) {
            fail(LOGIN_INVALID_RESPONSE_ERROR, e)
        }

        val newToken = session.token?.takeIf(String::isNotEmpty) ?: fail(LOGIN_FAILED_ERROR)

        // Credentials changed while logging in: this token belongs to the previous account
        if (loginEmail != email || loginPassword != password) {
            fail(LOGIN_FAILED_ERROR)
        }

        preferences.edit().putString(TOKEN_PREF, newToken).putInt(USER_ID_PREF, session.userId).apply()
        return newToken
    }

    // OkHttp interceptors can only fail with an IOException: any other exception escapes on the dispatcher thread.
    // repo-rules: allow own-exception - the auth interceptor cannot return an empty list or throw HttpException
    private fun fail(message: String, cause: Throwable? = null): Nothing = throw IOException(message, cause)

    private fun clearSession() {
        preferences.edit().remove(TOKEN_PREF).remove(USER_ID_PREF).apply()
    }

    override suspend fun getPopularManga(page: Int) = client.get(FilterList().searchUrl(page, ""), Fetch.XHR).parseAs<MangaListDto>().toMangasPage()

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = "$API_URL/obras/atualizadas-recentes".toHttpUrl().newBuilder()
            .addQueryParameter("limit", LIMIT.toString())
            .addQueryParameter("offset", ((page - 1) * LIMIT).toString())
            .addQueryParameter("formato", LATEST_FORMAT)
            .build()

        return client.get(url, Fetch.XHR).parseAs<MangaListDto>().toMangasPage()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList) = client.get(filters.searchUrl(page, query), Fetch.XHR, CacheControl.FORCE_NETWORK).parseAs<MangaListDto>().toMangasPage()

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val id = mangaIdFromUrl(url, baseUrl.toHttpUrl().host) ?: return null

        return client.get("$API_URL/obras/$id", Fetch.XHR).parseAs<MangaDetailsDto>().toSManga()
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val mangaId = manga.url.substringAfter("/obra/").toInt()
        val details = client.get("$API_URL/obras/$mangaId", Fetch.XHR, CacheControl.FORCE_NETWORK).parseAs<MangaDetailsDto>()
        val readIds = if (fetchDetails) readChapterIds(mangaId) else emptySet()

        return SMangaUpdate(details.toSManga(readIds), details.toChapterList())
    }

    // A history outage must not prevent opening a work.
    private suspend fun readChapterIds(mangaId: Int): Set<Int> = try {
        val url = "$API_URL/readings/user/$userId/chapters?obr_id=$mangaId"
        client.get(url, Fetch.XHR, CacheControl.FORCE_NETWORK, ensureSuccess = false).use {
            if (it.isSuccessful) it.parseAs<Set<Int>>() else emptySet()
        }
    } catch (_: IOException) {
        emptySet()
    } catch (_: SerializationException) {
        emptySet()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val fetch = Fetch.XHR.from(getChapterUrl(chapter))
        val url = "$API_URL/capitulos/${chapter.url.substringAfter("/capitulo/")}"
        val manifest = readerData<ChapterDetailsDto>(url, fetch)?.pageListUrl ?: return emptyList()
        return readerData<List<PageDto>>(manifest, fetch).orEmpty().toPageList()
    }

    private suspend inline fun <reified T> readerData(url: String, fetch: Fetch): T? = client.get(url, fetch, ensureSuccess = false).use {
        when {
            isUnavailableChapter(it.code) -> null
            !it.isSuccessful -> throw HttpException(it.code)
            else -> it.parseAs<T?>()
        }
    }

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData() = client.get("$API_URL/tags?formato=$FORMATS,10", Fetch.XHR).parseAs<JsonElement>()

    override fun getFilterList(data: JsonElement?) = FilterList(
        buildList {
            add(LibraryFilter())
            add(FormatFilter())
            add(StatusFilter())
            add(SortFilter())
            add(MinChapters())
            add(MaxChapters())
            add(HideAdult())
            data?.parseAs<List<OptionDto>>()?.takeIf { it.isNotEmpty() }?.let { add(TagFilter(it)) }
        },
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = EMAIL_PREF
            title = "E-mail"
            summary = "E-mail da conta usada para acessar o site"
            setDefaultValue("")
            setOnPreferenceChangeListener { _, _ ->
                clearSession()
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PASSWORD_PREF
            title = "Senha"
            summary = "Senha da conta usada para acessar o site"
            setDefaultValue("")
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setOnPreferenceChangeListener { _, _ ->
                clearSession()
                true
            }
        }.also(screen::addPreference)
    }

    companion object {
        private const val LOGIN_PATH = "/auth/login"

        private const val LATEST_FORMAT = "5"

        private const val EMAIL_PREF = "email"
        private const val PASSWORD_PREF = "password"
        private const val USER_ID_PREF = "user_id"
        private const val TOKEN_PREF = "token"

        private const val MISSING_CREDENTIALS_ERROR =
            "Configure e-mail e senha nas preferências da extensão"
        private const val LOGIN_FAILED_ERROR =
            "Falha no login. Verifique o e-mail e a senha nas preferências da extensão."
        private const val LOGIN_INVALID_RESPONSE_ERROR =
            "Falha no login. Não foi possível ler a resposta do site."
    }
}

internal fun isUnavailableChapter(code: Int) = code == 204 || code == 403 || code == 404 || code == 410

internal fun mangaIdFromUrl(url: HttpUrl, siteHost: String): Int? {
    val host = url.host.removePrefix("www.")
    if (host != siteHost && host != "mediocrescan.com") return null
    if (url.pathSegments.firstOrNull() != "obra") return null
    return url.pathSegments.getOrNull(1)?.toIntOrNull()
}
