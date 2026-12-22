package eu.kanade.tachiyomi.extension.pt.sakuramangas

import android.util.Log
import eu.kanade.tachiyomi.network.HttpException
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
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.Base64
import java.util.Collections
import java.util.Locale
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Source
abstract class SakuraMangas : KeiSource() {

    private val csrfLock = Mutex()
    private val homeCsrfLock = Mutex()
    private val readPaceLock = Mutex()
    private val captchaLock = Mutex()

    private val monotonicOrigin = TimeSource.Monotonic.markNow()
    private val readGuard = SakuraReadGuard()

    @Volatile
    private var catalogCsrf: String? = null

    @Volatile
    private var homeCsrf: String? = null

    @Volatile
    private var preferredWorkerBase: String = WORKER_BASE_WORKERS

    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }
    private val workerBridge by lazy { SakuraWorkerBridge(baseUrl, client) }

    // Bounded LRU holding per-chapter decryption keys and poly-auth headers for active readers.
    private val chapterMediaCache: MutableMap<Long, ChapterMediaContext> = Collections.synchronizedMap(
        object : LinkedHashMap<Long, ChapterMediaContext>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ChapterMediaContext>?): Boolean = size > MAX_CACHED_CHAPTERS
        },
    )

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        SakuraWebViewHeader.ensure(baseUrl)
        interceptors().removeAll { it.javaClass.simpleName == "CloudflareInterceptor" }
        addInterceptor(ImageRouteInterceptor())
        addInterceptor(::pageDecryptInterceptor)
        addInterceptor(SakuraChallengeInterceptor())
        // Pace chapter read requests separately to avoid per-IP burst limits.
        rateLimit(1, 3.seconds, 3.seconds) { isChapterReadEndpoint(it.encodedPath) }
        rateLimit(3, 1.seconds, 300.milliseconds)
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        SakuraWebViewHeader.ensure(baseUrl)
        removeAll("X-Requested-With")
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
        val reqHeaders = headersBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val resp = client.get(
            "$baseUrl/dist/sakura/models/home/__.home_maislidos.php",
            reqHeaders,
            Fetch.XHR.from("$baseUrl/"),
        ).parseAs<HomeMostReadResponseDto>()
        return MangasPage(
            mangas = resp.data.map { it.toSManga(baseUrl) },
            hasNextPage = false,
        )
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), hasNextPage = false)
        val homeUrl = "$baseUrl/"
        val csrf = ensureHomeCsrf()
        val reqHeaders = headersBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val formBody = FormBody.Builder()
            .add("csrf_home", csrf)
            .build()

        val resp = client.post(
            "$baseUrl/dist/sakura/models/home/__.home_ultimo.php",
            reqHeaders,
            Fetch.XHR.from(homeUrl),
            formBody,
            ensureSuccess = false,
        )

        val items = if (resp.code == 403 || resp.code == 419) {
            resp.close()
            val refreshedCsrf = ensureHomeCsrf(forceRefresh = true)
            val retryBody = FormBody.Builder()
                .add("csrf_home", refreshedCsrf)
                .build()
            client.post(
                "$baseUrl/dist/sakura/models/home/__.home_ultimo.php",
                reqHeaders,
                Fetch.XHR.from(homeUrl),
                retryBody,
            ).parseAs<List<HomeLatestItemDto>>()
        } else {
            if (!resp.isSuccessful) {
                val code = resp.code
                resp.close()
                throw HttpException(code)
            }
            resp.parseAs<List<HomeLatestItemDto>>()
        }

        return MangasPage(
            mangas = items.map { it.toSManga(baseUrl) },
            hasNextPage = false,
        )
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = searchCatalog(
        page = page,
        query = query,
        order = filters.firstInstanceOrNull<SortFilter>()?.value ?: "3",
        status = filters.firstInstanceOrNull<StatusFilter>()?.value.orEmpty(),
        demography = filters.firstInstanceOrNull<DemographyFilter>()?.value.orEmpty(),
    )

    override fun getFilterList(data: kotlinx.serialization.json.JsonElement?): FilterList = FilterList(
        SortFilter(),
        StatusFilter(),
        DemographyFilter(),
    )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val slug = url.pathSegments.takeIf { it.firstOrNull() == "obras" }?.getOrNull(1)?.takeIf(String::isNotBlank)
            ?: return null
        val ctx = openMangaContext(slug)
        return fetchMangaInfo(ctx).toSManga(baseUrl, ctx.slug, ctx.mangaId)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val ctx = openMangaContext(normalizeSlug(manga.url))
        return coroutineScope {
            val detailsDeferred = if (fetchDetails) async { fetchMangaInfo(ctx).toSManga(baseUrl, ctx.slug, ctx.mangaId) } else null
            val chaptersDeferred = if (fetchChapters) async { fetchAllChapters(ctx) } else null
            SMangaUpdate(
                manga = detailsDeferred?.await() ?: manga,
                chapters = chaptersDeferred?.await() ?: chapters,
            )
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val normPath = normalizeChapterPath(chapter.url)
        ensureReadPreflight(normPath)
        val pageUrl = "$baseUrl$normPath/"
        val pageStartMark = TimeSource.Monotonic.markNow()
        val pageResp = client.get(pageUrl, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK)
        val ua = pageResp.sentUserAgent()
        val doc = pageResp.asJsoup()

        val csrf = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: return emptyList()
        val challenge = doc.selectFirst("meta[name=header-challenge]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: return emptyList()
        val serverNow = doc.selectFirst("meta[name=server-now]")?.attr("content")?.toLongOrNull()
            ?: Clock.System.now().epochSeconds
        val chapterIdStr = doc.selectFirst("meta[chapter-id]")?.attr("chapter-id")?.takeIf(String::isNotBlank)
            ?: return emptyList()
        val chapterId = chapterIdStr.toLongOrNull() ?: return emptyList()
        val token = doc.selectFirst("meta[token]")?.attr("token")?.takeIf(String::isNotBlank)
            ?: return emptyList()
        val subtoken = doc.selectFirst("meta[subtoken]")?.attr("subtoken")?.takeIf(String::isNotBlank)
            ?: return emptyList()
        val polyHeaders = readerImageHeaders(doc) ?: run {
            Log.w(LOG_TAG, "kumo-seal did not open ($normPath)")
            throw HttpException(502)
        }

        val h1 = parseHydraChallengeJson(challenge)?.parseAs<HydraChallengeDto>() ?: return emptyList()
        val kaguyaFile = h1.kaguyaWorker?.takeIf(String::isNotBlank) ?: return emptyList()

        val wire = readerWire(doc)
        val (hydra, kaguya) = coroutineScope {
            val h = async { fetchWorkerScript("__hydra/${h1.surface}/${h1.workerFile}.js?transport=3", pageUrl) }
            val k = async { fetchWorkerScript("__kaguya/$kaguyaFile.js?transport=3", pageUrl) }
            h.await() to k.await()
        }

        val signalKey = "kaguya14-signal-v2:$subtoken:$chapterIdStr:$token"
        val signalJson = ClientSignalDto(
            cid = chapterId,
            ts = serverNow + 2L,
            forceCaptcha = false,
            reason = "normal",
            count = 0,
            touchPrimary = DEFAULT_TOUCH_PRIMARY,
        ).toJsonString()

        val prepared = workerBridge.prepareChapterRead(
            hydraSrc = hydra.source,
            hydraUrl = hydra.url,
            hydraFile = "${h1.workerFile}.js",
            kaguyaSrc = kaguya.source,
            kaguyaUrl = kaguya.url,
            kaguyaFile = "$kaguyaFile.js",
            challenge = challenge,
            algorithm = h1.algorithm,
            signalJson = signalJson,
            signalKey = signalKey,
            userAgent = ua,
        ) ?: run {
            Log.w(LOG_TAG, "prepareChapterRead returned null for $normPath")
            throw HttpException(502)
        }

        val proof = prepared.proof
        val clientSignalPayload = sealEnvelope(wire, prepared.signalInner, signalKey, 0, challenge)
        val readHeaders = headersBuilder()
            .set("X-Client-Signature", CHAPTER_CLIENT_SIG)
            .set("X-Verification-Key-1", CHAPTER_VERIFY_KEY_1)
            .set("X-Verification-Key-2", CHAPTER_VERIFY_KEY_2)
            .set("X-CSRF-Token", csrf)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val readBody = FormBody.Builder()
            .add("action", "read")
            .add("chapter_id", chapterIdStr)
            .add("token", token)
            .add("reader_state", "")
            .add("client_signal_payload", clientSignalPayload)
            .add("wire", wire)
            .add("proof", proof)
            .add("challenge", challenge)
            .addProbe(prepared.probe)
            .build()

        paceChapterRead(normPath)
        val readRaw = client.post(
            "$baseUrl$CHAPTER_READ_PATH",
            readHeaders,
            Fetch.XHR.from(pageUrl),
            readBody,
        ).use { it.body.bytes().decodeToString() }

        var readResp = parseChapterReadResponse(readRaw, normPath, "chapter_read")

        if (readResp.status == "captcha_required") {
            val (spacingMs, chapters) = readPaceLock.withLock { readGuard.recordCaptcha(nowMonoMs()) }
            Log.i(LOG_TAG, "captcha_required ($normPath): cooldown=${spacingMs}ms for $chapters chapters")
            readResp = resolveChapterCaptcha(
                initialResp = readResp,
                normPath = normPath,
                pageUrl = pageUrl,
                pageStartMark = pageStartMark,
                serverNow = serverNow,
                chapterId = chapterId,
                chapterIdStr = chapterIdStr,
                token = token,
                subtoken = subtoken,
                challenge = challenge,
                proof = proof,
                probe = prepared.probe,
                wire = wire,
                signalKey = signalKey,
                kaguya = kaguya,
                kaguyaFile = kaguyaFile,
                readHeaders = readHeaders,
                ua = ua,
            )
        }

        if (readResp.status != "success" && readResp.status != "captcha_ok") {
            if (readResp.status == "rate_limit") {
                recordRateLimit(readResp.message)
            }
            val msg = sanitizeServerMessage(readResp.message)
            Log.w(LOG_TAG, "chapter_read rejected ($normPath): status=${readResp.status}${if (msg.isNotEmpty()) " msg=$msg" else ""}")
            val code = if (readResp.status == "captcha_required" || readResp.status == "rate_limit") 429 else 502
            throw HttpException(code)
        }

        val payload = readResp.payload()
        val y1 = payload.encryptedEphemeralKey?.takeIf(String::isNotBlank)
        val encImgKey = payload.encryptedImageKey?.takeIf(String::isNotBlank)
        val encUrls = payload.encryptedUrls?.takeIf(String::isNotBlank)
        if (y1 == null || encImgKey == null || encUrls == null) {
            Log.w(LOG_TAG, "chapter_read missing keys ($normPath): y1=${y1 != null} imgKey=${encImgKey != null} urls=${encUrls != null}")
            throw HttpException(502)
        }

        val manifestJson = workerBridge.openChapterManifest(
            kaguyaSrc = kaguya.source,
            kaguyaUrl = kaguya.url,
            kaguyaFile = "$kaguyaFile.js",
            y1 = y1,
            subtoken = subtoken,
            challenge = challenge,
            encryptedImageKey = encImgKey,
            encryptedUrls = encUrls,
            userAgent = ua,
        ) ?: run {
            Log.w(LOG_TAG, "openChapterManifest returned null for $normPath")
            throw HttpException(502)
        }

        val manifest = runCatching { manifestJson.parseAs<PageManifestDto>() }
            .onFailure { t ->
                Log.w(LOG_TAG, "manifest parseAs failed ($normPath): ${t.javaClass.simpleName}")
            }
            .getOrNull()
            ?: throw HttpException(502)

        val aesKey = manifest.aesKey?.takeIf(String::isNotBlank)?.let { Base64.getDecoder().decode(it) }
        chapterMediaCache[chapterId] = ChapterMediaContext(
            referer = pageUrl,
            polyHeaders = polyHeaders,
            aesKey = aesKey,
        )

        val entries = buildPageEntries(manifest, pageUrl)
        if (entries.isEmpty()) {
            Log.w(LOG_TAG, "buildPageEntries returned empty ($normPath)")
            throw HttpException(502)
        }
        return entries.mapIndexed { index, entry ->
            val taggedUrl = "${entry.url}#sakura=${chapterId}_${entry.pageNumber}_${if (entry.encrypted) 1 else 0}"
            Page(index, imageUrl = taggedUrl)
        }
    }

    override fun getImageRequest(page: Page): Request {
        val rawUrl = page.imageUrl!!
        val marker = rawUrl.substringAfter("#sakura=", "")
        val cleanUrl = rawUrl.substringBefore("#sakura=")
        val parts = marker.split("_")
        if (parts.size != 3) {
            return super.getImageRequest(page)
        }
        val chapterId = parts[0].toLongOrNull() ?: return super.getImageRequest(page)
        val pageNum = parts[1].toIntOrNull() ?: return super.getImageRequest(page)
        val encrypted = parts[2] == "1"
        val ctx = chapterMediaCache[chapterId] ?: return Request.Builder().url(cleanUrl).headers(headers).build()

        val pageHeaders = headersBuilder().apply {
            set("Accept", pageAcceptHeader(encrypted))
            ctx.polyHeaders.forEach { (k, v) -> set(k, v) }
        }.build()

        return Request.Builder()
            .url(cleanUrl)
            .headers(pageHeaders)
            .fetch(Fetch.XHR.from(ctx.referer))
            .tag(SakuraPageTag::class.java, SakuraPageTag(chapterId, pageNum, encrypted))
            .build()
    }

    private fun pageDecryptInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val tag = request.tag(SakuraPageTag::class.java) ?: return response
        if (!response.isSuccessful || !tag.encrypted) return response

        val aesKey = chapterMediaCache[tag.chapterId]?.aesKey ?: return response
        val rawBytes = response.body.bytes()
        if (!isSkpgEnvelope(rawBytes)) {
            val openMime = detectImageMime(rawBytes)?.toMediaType() ?: response.body.contentType()
            return response.newBuilder().body(rawBytes.toResponseBody(openMime)).build()
        }
        val plainBytes = decryptSkpgPage(rawBytes, aesKey, tag.chapterId, tag.pageNumber)
            ?: return response.newBuilder().body(rawBytes.toResponseBody(response.body.contentType())).build()
        val mime = detectImageMime(plainBytes) ?: "image/jpeg"
        return response.newBuilder()
            .body(plainBytes.toResponseBody(mime.toMediaType()))
            .build()
    }

    private suspend fun searchCatalog(
        page: Int,
        query: String = "",
        order: String = "3",
        status: String = "",
        demography: String = "",
    ): MangasPage {
        val offset = ((page - 1).coerceAtLeast(0)) * CATALOG_PAGE_SIZE
        val catalogUrl = "$baseUrl/obras/"
        val csrf = ensureCatalogCsrf()
        val reqHeaders = headersBuilder()
            .set("X-CSRF-TOKEN", csrf)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val formBody = FormBody.Builder()
            .add("search", query)
            .add("tags", "")
            .add("excludeTags", "")
            .add("order", order)
            .add("demography", demography)
            .add("classification", "")
            .add("status", status)
            .add("author", "")
            .add("offset", offset.toString())
            .add("limit", CATALOG_PAGE_SIZE.toString())
            .build()

        val resp = client.post(
            "$baseUrl/dist/sakura/models/obras/obras__buscar.php",
            reqHeaders,
            Fetch.XHR.from(catalogUrl),
            formBody,
            ensureSuccess = false,
        )

        val envelope = if (resp.code == 403 || resp.code == 419) {
            resp.close()
            val refreshedCsrf = ensureCatalogCsrf(forceRefresh = true)
            val retryHeaders = headersBuilder()
                .set("X-CSRF-TOKEN", refreshedCsrf)
                .set("X-Requested-With", "XMLHttpRequest")
                .build()
            client.post(
                "$baseUrl/dist/sakura/models/obras/obras__buscar.php",
                retryHeaders,
                Fetch.XHR.from(catalogUrl),
                formBody,
            ).parseAs<EncryptedPayloadDto>()
        } else {
            if (!resp.isSuccessful) {
                val code = resp.code
                resp.close()
                throw HttpException(code)
            }
            resp.parseAs<EncryptedPayloadDto>()
        }

        val decoded = decodeObrasPayload(envelope.payload!!).parseAs<CatalogResponseDto>()
        return MangasPage(
            mangas = decoded.data.map { it.toSManga(baseUrl) },
            hasNextPage = decoded.hasMore,
        )
    }

    private suspend fun ensureCatalogCsrf(forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            catalogCsrf?.let { return it }
        }
        return csrfLock.withLock {
            if (!forceRefresh) {
                catalogCsrf?.let { return@withLock it }
            }
            val doc = client.get("$baseUrl/obras/", Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup()
            val token = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf(String::isNotBlank)
                ?: throw HttpException(403)
            catalogCsrf = token
            token
        }
    }

    private suspend fun ensureHomeCsrf(forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            homeCsrf?.let { return it }
        }
        return homeCsrfLock.withLock {
            if (!forceRefresh) {
                homeCsrf?.let { return@withLock it }
            }
            val doc = client.get("$baseUrl/", Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup()
            val token = doc.selectFirst("meta[csrf-token]")?.attr("csrf-token")?.takeIf(String::isNotBlank)
                ?: doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf(String::isNotBlank)
                ?: throw HttpException(403)
            homeCsrf = token
            token
        }
    }

    private suspend fun openMangaContext(slug: String): MangaContext {
        val cleanSlug = normalizeSlug(slug)
        val pageUrl = "$baseUrl/obras/$cleanSlug/"
        val pageResp = client.get(pageUrl, Fetch.DOCUMENT.from("$baseUrl/obras/"), CacheControl.FORCE_NETWORK)
        val ua = pageResp.sentUserAgent()
        val doc = pageResp.asJsoup()

        val mangaId = doc.selectFirst("meta[manga-id]")?.attr("manga-id")?.takeIf(String::isNotBlank)
            ?: doc.selectFirst("meta[name=manga-id]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: throw HttpException(404)
        val csrf = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: throw HttpException(403)
        val challenge = doc.selectFirst("meta[name=header-challenge]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: throw HttpException(403)
        val h1 = parseHydraChallengeJson(challenge)?.parseAs<HydraChallengeDto>()
            ?: throw HttpException(502)

        val hydra = fetchWorkerScript("__hydra/${h1.surface}/${h1.workerFile}.js?transport=3", pageUrl)
        val hydraProof = workerBridge.solveHydra(hydra.source, hydra.url, "${h1.workerFile}.js", challenge, h1.algorithm, ua)
            ?: throw HttpException(502)

        return MangaContext(
            slug = cleanSlug,
            pageUrl = pageUrl,
            mangaId = mangaId,
            csrf = csrf,
            challenge = challenge,
            proof = hydraProof.proof,
            probe = hydraProof.probe,
        )
    }

    private fun mangaRequestHeaders(ctx: MangaContext) = headersBuilder()
        .set("X-Verification-Key-1", MANGA_VERIFY_KEY_1)
        .set("X-Verification-Key-2", MANGA_VERIFY_KEY_2)
        .set("X-Client-Signature", MANGA_CLIENT_SIG)
        .set("X-CSRF-Token", ctx.csrf)
        .set("X-Requested-With", "XMLHttpRequest")
        .build()

    private fun parseChapterReadResponse(raw: String, normPath: String, label: String): ChapterReadResponseDto {
        val decoded = runCatching { raw.parseAs<EncryptedMangaDto>().enc }
            .getOrNull()
            ?.takeIf(String::isNotBlank)
            ?.let { enc ->
                runCatching { decodeMangaEnc(enc) }
                    .onFailure { t -> Log.w(LOG_TAG, "$label decodeMangaEnc failed ($normPath): ${t.javaClass.simpleName}") }
                    .getOrNull()
            }
            ?: raw

        return runCatching { decoded.parseAs<ChapterReadResponseDto>() }
            .onFailure { t ->
                Log.w(LOG_TAG, "$label parseAs failed ($normPath): ${t.javaClass.simpleName}")
            }
            .getOrNull()
            ?: throw HttpException(502)
    }

    private suspend fun resolveChapterCaptcha(
        initialResp: ChapterReadResponseDto,
        normPath: String,
        pageUrl: String,
        pageStartMark: TimeMark,
        serverNow: Long,
        chapterId: Long,
        chapterIdStr: String,
        token: String,
        subtoken: String,
        challenge: String,
        proof: String,
        probe: String,
        wire: String,
        signalKey: String,
        kaguya: WorkerScript,
        kaguyaFile: String,
        readHeaders: Headers,
        ua: String,
    ): ChapterReadResponseDto = captchaLock.withLock {
        var currentResp = initialResp
        for (attempt in 1..MAX_CAPTCHA_ATTEMPTS) {
            val receivedMark = TimeSource.Monotonic.markNow()
            val capData = currentResp.payload()
            val capY1 = capData.encryptedEphemeralKey?.takeIf(String::isNotBlank)
            val capKeyEnc = capData.encryptedPayloadKey?.takeIf(String::isNotBlank)
            val capPayloadEnc = capData.encryptedPayload?.takeIf(String::isNotBlank)
            if (capY1 == null || capKeyEnc == null || capPayloadEnc == null) {
                Log.w(LOG_TAG, "captcha missing encrypted fields ($normPath, attempt=$attempt)")
                throw HttpException(429)
            }

            val capJson = workerBridge.openCaptchaChallenge(
                kaguyaSrc = kaguya.source,
                kaguyaUrl = kaguya.url,
                kaguyaFile = "$kaguyaFile.js",
                y1 = capY1,
                subtoken = subtoken,
                challenge = challenge,
                encryptedPayloadKey = capKeyEnc,
                encryptedPayload = capPayloadEnc,
                userAgent = ua,
            ) ?: run {
                Log.w(LOG_TAG, "openCaptchaChallenge returned null ($normPath, attempt=$attempt)")
                throw HttpException(429)
            }

            val capPayload = runCatching { capJson.parseAs<CaptchaChallengePayloadDto>() }.getOrNull()
                ?: run {
                    Log.w(LOG_TAG, "captcha payload parseAs failed ($normPath, attempt=$attempt)")
                    throw HttpException(429)
                }
            val capKeyLatin1 = decodeCaptchaKeyLatin1(capPayload.k)
            if (capKeyLatin1 == null || capPayload.t.isBlank()) {
                Log.w(LOG_TAG, "captcha key or token invalid ($normPath, attempt=$attempt)")
                throw HttpException(429)
            }

            val solution = withContext(Dispatchers.Default) {
                val bgBytes = runCatching { Base64.getDecoder().decode(capPayload.i) }.getOrNull() ?: return@withContext null
                val spBytes = runCatching { Base64.getDecoder().decode(capPayload.s) }.getOrNull() ?: return@withContext null
                val bg = decodeAndroidRgbaImage(bgBytes) ?: return@withContext null
                val sp = decodeAndroidRgbaImage(spBytes) ?: return@withContext null
                solveCaptchaChallenge(bg, sp, capPayload)
            } ?: run {
                Log.w(LOG_TAG, "captcha visual solve failed ($normPath, attempt=$attempt)")
                throw HttpException(429)
            }

            val remainMs = solution.waitMs - receivedMark.elapsedNow().inWholeMilliseconds
            if (remainMs > 0L) {
                delay(remainMs)
            }

            val submittedAt = Clock.System.now().toEpochMilliseconds()
            val elapsedMs = maxOf(solution.waitMs, receivedMark.elapsedNow().inWholeMilliseconds)
            val renderedAt = submittedAt - elapsedMs
            val verifyJson = CaptchaVerifyPayloadDto(
                links = solution.links,
                renderedAt = renderedAt,
                submittedAt = submittedAt,
            ).toJsonString()
            val verifySignalJson = ClientSignalDto(
                cid = chapterId,
                ts = serverNow + pageStartMark.elapsedNow().inWholeSeconds.coerceAtLeast(3L),
                forceCaptcha = false,
                reason = "captcha_verify",
                count = 0,
                touchPrimary = DEFAULT_TOUCH_PRIMARY,
            ).toJsonString()

            val (captchaInner, verifySignalInner) = workerBridge.sealCaptchaVerify(
                kaguyaSrc = kaguya.source,
                kaguyaUrl = kaguya.url,
                challenge = challenge,
                kaguyaFile = "$kaguyaFile.js",
                captchaJson = verifyJson,
                captchaKeyB64 = capPayload.k,
                signalJson = verifySignalJson,
                signalKey = signalKey,
                userAgent = ua,
            ) ?: run {
                Log.w(LOG_TAG, "sealCaptchaVerify returned null ($normPath, attempt=$attempt)")
                throw HttpException(429)
            }

            val captchaPayloadSealed = sealEnvelope(wire, captchaInner, capKeyLatin1, 0, challenge)
            val verifySignalSealed = sealEnvelope(wire, verifySignalInner, signalKey, 0, challenge)
            val verifyBody = FormBody.Builder()
                .add("action", "captcha_verify")
                .add("chapter_id", chapterIdStr)
                .add("token", token)
                .add("reader_state", "")
                .add("captcha_token", capPayload.t)
                .add("captcha_payload", captchaPayloadSealed)
                .add("client_signal_payload", verifySignalSealed)
                .add("wire", wire)
                .add("proof", proof)
                .add("challenge", challenge)
                .addProbe(probe)
                .build()

            val verifyRaw = client.post(
                "$baseUrl$CHAPTER_READ_PATH",
                readHeaders,
                Fetch.XHR.from(pageUrl),
                verifyBody,
            ).use { it.body.bytes().decodeToString() }

            val verifyResp = parseChapterReadResponse(verifyRaw, normPath, "captcha_verify")
            if (verifyResp.status == "captcha_ok" || verifyResp.status == "success") {
                val (hourlyReads, hourlyCaptchas) = readPaceLock.withLock {
                    val now = nowMonoMs()
                    readGuard.recentReadsInHour(now) to readGuard.recentCaptchasInHour(now)
                }
                val minFmt = String.format(Locale.US, "%.3f", solution.match.minScore)
                val marginFmt = String.format(Locale.US, "%.3f", solution.match.margin)
                Log.i(LOG_TAG, "captcha_ok ($normPath, attempt=$attempt): min=$minFmt margin=$marginFmt hour=$hourlyReads/$HOURLY_READ_BUDGET captchas=$hourlyCaptchas")
                return@withLock verifyResp
            }
            if (verifyResp.status == "rate_limit") {
                recordRateLimit(verifyResp.message)
                val msg = sanitizeServerMessage(verifyResp.message)
                Log.w(LOG_TAG, "captcha_verify rate_limit ($normPath): $msg")
                throw HttpException(429)
            }
            if (verifyResp.status == "captcha_invalid" && attempt < MAX_CAPTCHA_ATTEMPTS) {
                Log.w(LOG_TAG, "captcha_verify invalid ($normPath, attempt=$attempt), retrying")
                currentResp = verifyResp
                continue
            }
            val msg = sanitizeServerMessage(verifyResp.message)
            Log.w(LOG_TAG, "captcha_verify rejected ($normPath, attempt=$attempt): status=${verifyResp.status}${if (msg.isNotEmpty()) " msg=$msg" else ""}")
            throw HttpException(if (verifyResp.status == "captcha_invalid" || verifyResp.status == "captcha_required") 429 else 502)
        }
        throw HttpException(429)
    }

    private suspend fun recordRateLimit(message: String?) {
        val waitMs = rateLimitWaitMillis(message, Clock.System.now().toEpochMilliseconds())
        readPaceLock.withLock { readGuard.recordRateLimit(nowMonoMs(), waitMs) }
    }

    private fun nowMonoMs(): Long = monotonicOrigin.elapsedNow().inWholeMilliseconds

    private suspend fun ensureReadPreflight(normPath: String) {
        val state = readPaceLock.withLock { readGuard.preflight(nowMonoMs()) }
        if (state != ReadPreflightResult.ALLOWED) {
            Log.w(LOG_TAG, "chapter_read paused ($normPath): guard=$state")
            throw HttpException(429)
        }
    }

    private suspend fun paceChapterRead(normPath: String) {
        readPaceLock.withLock {
            val before = nowMonoMs()
            val state = readGuard.preflight(before)
            if (state != ReadPreflightResult.ALLOWED) {
                Log.w(LOG_TAG, "chapter_read paused ($normPath): guard=$state")
                throw HttpException(429)
            }
            val waitMs = readGuard.nextWaitMillis(before, Random.nextDouble())
            if (waitMs > 0L) {
                delay(waitMs)
            }
            readGuard.recordReadAttempt(nowMonoMs())
        }
    }

    private suspend fun fetchMangaInfo(ctx: MangaContext): MangaInfoDto {
        var currentCtx = ctx
        var refreshed = false
        var raw = ""
        while (true) {
            val body = FormBody.Builder()
                .add("manga_id", currentCtx.mangaId)
                .add("proof", currentCtx.proof)
                .add("challenge", currentCtx.challenge)
                .addProbe(currentCtx.probe)
                .build()
            val resp = client.post(
                "$baseUrl/dist/sakura/models/manga/..__obf__manga_info.php",
                mangaRequestHeaders(currentCtx),
                Fetch.XHR.from(currentCtx.pageUrl),
                body,
                ensureSuccess = false,
            )
            if ((resp.code == 403 || resp.code == 419) && !refreshed) {
                resp.close()
                currentCtx = openMangaContext(currentCtx.slug)
                refreshed = true
                continue
            }
            if (!resp.isSuccessful) {
                val code = resp.code
                resp.close()
                throw HttpException(code)
            }
            raw = resp.use { it.body.bytes().decodeToString() }
            break
        }

        val decoded = unwrapMangaJson(raw, "manga_info")
            ?: throw HttpException(502)
        return runCatching { decoded.parseAs<MangaInfoDto>() }.getOrElse { t ->
            Log.w(LOG_TAG, "manga_info parseAs failed: ${t.javaClass.simpleName}")
            throw HttpException(502)
        }
    }

    private suspend fun fetchAllChapters(ctx: MangaContext): List<SChapter> {
        var currentCtx = ctx
        var refreshed = false
        val groups = mutableListOf<ChapterGroupDto>()
        var offset = 0
        while (true) {
            val body = FormBody.Builder()
                .add("manga_id", currentCtx.mangaId)
                .add("offset", offset.toString())
                .add("order", "desc")
                .add("limit", CHAPTER_PAGE_SIZE.toString())
                .add("proof", currentCtx.proof)
                .add("challenge", currentCtx.challenge)
                .addProbe(currentCtx.probe)
                .build()
            val resp = client.post(
                "$baseUrl/dist/sakura/models/manga/..__obf__manga_capitulos.php",
                mangaRequestHeaders(currentCtx),
                Fetch.XHR.from(currentCtx.pageUrl),
                body,
                ensureSuccess = false,
            )
            if ((resp.code == 403 || resp.code == 419) && !refreshed) {
                resp.close()
                currentCtx = openMangaContext(currentCtx.slug)
                refreshed = true
                continue
            }
            if (!resp.isSuccessful) {
                val code = resp.code
                resp.close()
                throw HttpException(code)
            }
            val raw = resp.use { it.body.bytes().decodeToString() }

            val decoded = unwrapMangaJson(raw, "manga_capitulos")
            if (decoded == null) {
                if (offset == 0) throw HttpException(502)
                break
            }
            val batch = runCatching { decoded.parseAs<ChaptersPageDto>() }
                .onFailure { t ->
                    Log.w(LOG_TAG, "manga_capitulos parseAs failed (offset=$offset): ${t.javaClass.simpleName}")
                }
                .getOrNull()
            if (batch == null) {
                if (offset == 0) throw HttpException(502)
                break
            }
            if (batch.data.isEmpty()) break
            groups += batch.data
            if (!batch.hasMore) break
            offset += batch.data.size
        }
        return flattenChapters(groups).map(ParsedChapter::toSChapter)
    }

    private fun unwrapMangaJson(raw: String, endpoint: String): String? {
        val enc = runCatching { raw.parseAs<EncryptedMangaDto>().enc }
            .getOrNull()
            ?.takeIf(String::isNotBlank)
        val decoded = if (enc != null) {
            runCatching { decodeMangaEnc(enc) }.getOrElse { t ->
                Log.w(LOG_TAG, "$endpoint decodeMangaEnc failed: ${t.javaClass.simpleName}")
                return null
            }
        } else {
            raw
        }
        val obj = runCatching { decoded.parseAs<JsonObject>() }.getOrNull()
        val hasError = obj == null ||
            obj["erro"] != null ||
            obj["error"] != null ||
            obj["success"]?.jsonPrimitive?.contentOrNull == "false" ||
            (endpoint == "manga_info" && "titulo" !in obj && "sinopse" !in obj && "id" !in obj)
        if (hasError) {
            val status = obj?.get("status")?.jsonPrimitive?.contentOrNull
            val msg = sanitizeServerMessage(obj?.get("message")?.jsonPrimitive?.contentOrNull)
            Log.w(LOG_TAG, "$endpoint unexpected payload (enc=${enc != null}, len=${decoded.length}) status=$status msg=$msg")
            if (status == "rate_limit") throw HttpException(429)
            return null
        }
        return decoded
    }

    private suspend fun fetchWorkerScript(relativePath: String, referer: String): WorkerScript {
        val workerHeaders = headersBuilder()
            .set("Accept", "*/*")
            .set("Sec-Fetch-Dest", "worker")
            .set("Sec-Fetch-Mode", "same-origin")
            .set("Sec-Fetch-Site", "same-origin")
            .build()
        var lastCode = 0
        var lastCt = ""
        for (base in workerBaseCandidates(preferredWorkerBase)) {
            val url = "$baseUrl$base$relativePath"
            noRedirectClient.get(
                url,
                workerHeaders,
                Fetch.SCRIPT.from(referer),
                ensureSuccess = false,
            ).use { resp ->
                lastCode = resp.code
                lastCt = resp.header("Content-Type").orEmpty()
                val body = resp.body.bytes().decodeToString()
                if (isValidWorkerScript(resp.code, lastCt, body)) {
                    preferredWorkerBase = base
                    return WorkerScript(url, body)
                }
            }
        }
        Log.w(LOG_TAG, "fetchWorkerScript failed ($relativePath): lastCode=$lastCode ct=$lastCt")
        throw HttpException(502)
    }

    private fun FormBody.Builder.addProbe(probe: String): FormBody.Builder = apply {
        // Only the VMIE Hydra returns a probe, and its proof is refused without it.
        if (probe.isNotEmpty()) add("probe", probe)
    }

    private class WorkerScript(val url: String, val source: String)

    private fun Response.sentUserAgent(): String {
        val uaName = "User-Agent" // repo-rules: allow hardcoded-user-agent - read runtime UA for Hydra
        return (networkResponse?.request ?: request).header(uaName)
            ?: headers[uaName]
            ?: ""
    }

    private class MangaContext(
        val slug: String,
        val pageUrl: String,
        val mangaId: String,
        val csrf: String,
        val challenge: String,
        val proof: String,
        val probe: String,
    )

    private class ChapterMediaContext(
        val referer: String,
        val polyHeaders: Map<String, String>,
        val aesKey: ByteArray?,
    )

    private class SakuraPageTag(
        val chapterId: Long,
        val pageNumber: Int,
        val encrypted: Boolean,
    )

    companion object {
        private const val LOG_TAG = "SakuraMangas"
        private const val CATALOG_PAGE_SIZE = 20
        private const val CHAPTER_PAGE_SIZE = 50
        private const val MAX_CACHED_CHAPTERS = 32
        private const val MAX_CAPTCHA_ATTEMPTS = 3

        private const val MANGA_VERIFY_KEY_1 = "927c3574-4702-4ede-9d4b-70cc2d66b09b"
        private const val MANGA_VERIFY_KEY_2 = "03eb3f36-f92f-4516-8d94-f74c5316a623"
        private const val MANGA_CLIENT_SIG = "MangaSig_23a09a0b13760be2"

        private const val CHAPTER_CLIENT_SIG = "ChapterSig_037cc0882bfa7eee"
        private const val CHAPTER_VERIFY_KEY_1 = "7ac3b23f-60a8-41d2-8138-dd505359d9a3"
        private const val CHAPTER_VERIFY_KEY_2 = "9f03071a-5b63-476a-87e8-a838c6a1c5a7"
    }
}
