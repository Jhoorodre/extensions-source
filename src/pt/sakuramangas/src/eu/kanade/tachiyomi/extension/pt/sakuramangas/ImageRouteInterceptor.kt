package eu.kanade.tachiyomi.extension.pt.sakuramangas

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

private const val PREFERRED_IMAGE_PREFIX = "/imagens%2F"
private const val LEGACY_IMAGE_PREFIX = "/imagens/"

internal fun oldImageRoute(url: HttpUrl): HttpUrl? {
    val path = url.encodedPath
    if (!path.startsWith(PREFERRED_IMAGE_PREFIX, ignoreCase = true)) return null
    val legacyPath = LEGACY_IMAGE_PREFIX + path.substring(PREFERRED_IMAGE_PREFIX.length)
    return url.newBuilder().encodedPath(legacyPath).build()
}

internal class ImageRouteInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fallbackUrl = oldImageRoute(request.url) ?: return chain.proceed(request)
        val fallback = request.newBuilder().url(fallbackUrl).build()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            // An unsolved Cloudflare challenge throws instead of returning its 403
            if (chain.call().isCanceled()) throw e
            return chain.proceed(fallback)
        }
        if (response.code != 403 && response.code != 404) return response
        response.close()
        return chain.proceed(fallback)
    }
}
