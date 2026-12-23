package eu.kanade.tachiyomi.extension.pt.sakuramangas

import android.util.Log
import keiyoushi.lib.webviewpatch.webViewPatches
import keiyoushi.utils.applicationContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Stops the app's WebView from sending `X-Requested-With` with the Keiyoushi Runtime's native patch.
 * [await] answers `false` when the runtime is missing or can't patch this device, so the caller can fall back to the
 * origin-matched header rule.
 */
internal object SakuraWebViewPatch {
    private val patches by lazy { webViewPatches(applicationContext) { stripRequestedWith() } }

    suspend fun await(apply: suspend () -> Unit = { patches.await() }): Boolean = try {
        apply()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // Also Errors: Suwayomi has no runtime classes to load
        Log.w("SakuraMangasWebView", "Runtime patch unavailable: ${e.javaClass.simpleName}: ${e.message}")
        false
    }
}
