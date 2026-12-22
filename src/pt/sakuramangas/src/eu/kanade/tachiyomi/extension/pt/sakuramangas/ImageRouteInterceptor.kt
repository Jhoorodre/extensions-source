package eu.kanade.tachiyomi.extension.pt.sakuramangas

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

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
        val response = chain.proceed(request)
        if (response.code != 403 && response.code != 404) return response
        val fallbackUrl = oldImageRoute(request.url) ?: return response
        response.close()
        return chain.proceed(request.newBuilder().url(fallbackUrl).build())
    }
}
