package eu.kanade.tachiyomi.extension.pt.sakuramangas

import android.util.Log
import keiyoushi.utils.runWebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Configures Android WebView's Default Profile to strip Android's injected `X-Requested-With`
 * header on `sakuramangas.org` proactively, so both manual `WebViewActivity` (globe icon) and
 * automatic `SakuraChallengeInterceptor` passes avoid Cloudflare's hard WAF block.
 */
internal object SakuraWebViewHeader {

    private const val TAG = "SakuraMangasWebView"
    private val configuredOrigins = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = AtomicBoolean(false)
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    fun originRulesFor(url: String?): Set<String> {
        if (url.isNullOrBlank()) return emptySet()
        val parsed = url.toHttpUrlOrNull() ?: return emptySet()
        if (parsed.scheme != "https" && parsed.scheme != "http") return emptySet()
        val origin = "${parsed.scheme}://${parsed.host}"
        return setOf(origin, "${parsed.scheme}://*.${parsed.host}")
    }

    fun ensure(baseUrl: String?) {
        val rules = originRulesFor(baseUrl)
        val exactOrigin = rules.firstOrNull { !it.contains('*') } ?: return
        if (exactOrigin in configuredOrigins) return
        if (!inFlight.compareAndSet(false, true)) return

        runCatching {
            scope.launch {
                try {
                    if (SakuraWebViewPatch.await()) {
                        configuredOrigins.addAll(rules)
                        return@launch
                    }
                    runWebView<Unit>(timeout = 5.seconds) {
                        if (originMatchedHeaderSupported) {
                            try {
                                setOriginMatchedHeader("X-Requested-With", "", rules)
                                configuredOrigins.addAll(rules)
                            } catch (e: IllegalArgumentException) {
                                if (rules.size > 1) {
                                    setOriginMatchedHeader("X-Requested-With", "", setOf(exactOrigin))
                                    configuredOrigins.add(exactOrigin)
                                } else {
                                    throw e
                                }
                            }
                        }
                        resolve(Unit)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to configure WebView X-Requested-With rule: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    inFlight.set(false)
                }
            }
        }.onFailure {
            inFlight.set(false)
        }
    }
}
