package eu.kanade.tachiyomi.extension.pt.sakuramangas

import android.webkit.CookieManager
import keiyoushi.utils.runWebView
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Solves Cloudflare challenges inside a WebView using OkHttp's runtime User-Agent while stripping
 * Android WebView's injected `X-Requested-With` header, avoiding the site's hard WAF block and
 * issuing a `cf_clearance` cookie valid for subsequent OkHttp calls.
 */
internal class SakuraChallengeInterceptor : Interceptor {

    private val lock = Any()

    @Volatile
    private var passes = 0

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val passesBefore = passes
        val response = chain.proceed(request)
        if (!response.isCloudflareChallenge()) return response
        response.close()
        synchronized(lock) {
            if (passes == passesBefore) {
                pass(chain, request)
                passes++
            }
        }
        return chain.proceed(request)
    }

    private fun pass(chain: Interceptor.Chain, request: Request) {
        val origin = "${request.url.scheme}://${request.url.host}"
        val targetUrl = challengeNavigationUrl(request, origin)
        val requestUa = request.header(USER_AGENT_HEADER).orEmpty()
        try {
            val previous = clearance(origin)
            // Not runWebViewBlocking: its watcher.cancel() is a static call on the Job interface, which dex2jar
            // (Suwayomi) turns into IncompatibleClassChangeError.
            runBlocking {
                val patched = SakuraWebViewPatch.await()
                runWebView<Unit>(TIMEOUT) {
                    if (requestUa.isNotBlank()) {
                        userAgent = requestUa
                    }
                    if (!patched && originMatchedHeaderSupported) {
                        val rules = SakuraWebViewHeader.originRulesFor(origin).ifEmpty { setOf(origin) }
                        try {
                            setOriginMatchedHeader("X-Requested-With", "", rules)
                        } catch (e: IllegalArgumentException) {
                            if (rules.size > 1) {
                                setOriginMatchedHeader("X-Requested-With", "", setOf(origin))
                            } else {
                                throw e
                            }
                        }
                    }
                    poll(POLL_INTERVAL) {
                        if (chain.call().isCanceled()) {
                            reject(IOException("Canceled")) // repo-rules: allow own-exception - OkHttp reports a canceled call as IOException
                        }
                        val current = clearance(origin)
                        if (current != null && current != previous) {
                            resolve(Unit)
                        }
                    }
                    loadUrl(targetUrl)
                }
            }
            CookieManager.getInstance().flush()
            if (clearance(origin) == null) {
                fail("O Sakura Mangás recusou a verificação do Cloudflare. Verifique a conexão e tente novamente.")
            }
        } catch (e: UnsupportedOperationException) {
            fail("Atualize o Android System WebView para passar pela verificação do Cloudflare.", e)
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            fail("Abra o Sakura Mangás no WebView do aplicativo para passar pela verificação do Cloudflare.", e)
        }
    }

    private fun clearance(origin: String): String? = CookieManager.getInstance().getCookie(origin)
        ?.split("; ")
        ?.firstOrNull { it.startsWith("cf_clearance=") }

    private fun fail(message: String, cause: Throwable? = null): Nothing = throw IOException(message, cause) // repo-rules: allow own-exception - OkHttp Interceptor requires IOException

    companion object {
        private const val USER_AGENT_HEADER = "User-Agent" // repo-rules: allow hardcoded-user-agent - read runtime UA for Cloudflare WebView pass
        private val TIMEOUT = 30.seconds
        private val POLL_INTERVAL = 250.milliseconds

        private val SUBRESOURCE_PREFIXES = listOf(
            "/dist/",
            "/imagens/",
            "/imagens%2f",
        )

        private val SUBRESOURCE_SUFFIXES = listOf(
            ".php",
            ".js",
            ".css",
            ".bin",
            ".json",
            ".jpg",
            ".jpeg",
            ".png",
            ".webp",
            ".avif",
            ".gif",
            ".svg",
            ".ico",
            ".woff",
            ".woff2",
        )

        private fun isSubresourcePath(rawPath: String): Boolean {
            val path = rawPath.lowercase().substringBefore('?').substringBefore('#')
            return SUBRESOURCE_PREFIXES.any { path.startsWith(it) } ||
                SUBRESOURCE_SUFFIXES.any { path.endsWith(it) }
        }

        internal fun challengeNavigationUrl(request: Request, origin: String): String {
            val url = request.url
            val isSubresource = request.method != "GET" || isSubresourcePath(url.encodedPath)
            if (!isSubresource) return url.toString()

            val referer = request.header("Referer")?.trim()
            if (!referer.isNullOrEmpty() && referer.startsWith(origin)) {
                val refPath = referer.removePrefix(origin)
                if (!isSubresourcePath(refPath)) {
                    return referer
                }
            }
            return "$origin/obras/"
        }
    }
}

internal fun Response.isCloudflareChallenge(): Boolean {
    if (code != 403 && code != 503) return false
    if (header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) return true
    // PHP endpoints return HTTP 403 JSON when CSRF/Hydra expires; never open a WebView for those.
    val contentType = header("Content-Type") ?: body.contentType()?.toString()
    if (contentType?.contains("application/json", ignoreCase = true) == true) return false
    val snippet = try {
        peekBody(8192).string()
    } catch (_: IOException) {
        ""
    }
    return snippet.contains("_cf_chl_opt") ||
        snippet.contains("__cf_chl_") ||
        snippet.contains("cf-turnstile") ||
        snippet.contains("/cdn-cgi/challenge-platform") ||
        snippet.contains("Just a moment") ||
        snippet.contains("Um momento")
}
