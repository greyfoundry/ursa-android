package dev.astoris.ursa.core.network

import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/** Shared phone/watch cookies; only the session credential enters the existing encrypted token store. */
internal class KumaSessionCookies(private val origin: HttpUrl, proxyCookieHeader: String = "") : CookieJar {
    @Serializable
    private data class SavedSession(val origin: String, val cookies: List<String>)
    private val cookies = mutableListOf<Cookie>()
    private val proxyCookies = proxyCookieHeader.split(';').mapNotNull { Cookie.parse(origin, it.trim()) }
        .filter { it.name !in AUTH_COOKIES }
        .map { Cookie.Builder().name(it.name).value(it.value).hostOnlyDomain(origin.host).path("/").build() }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!sameOrigin(url)) return
        cookies.filter { it.name in AUTH_COOKIES && it.matches(origin) }.forEach { cookie ->
            this.cookies.removeAll { it.name == cookie.name }
            if (cookie.expiresAt > System.currentTimeMillis()) this.cookies.add(cookie)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        if (sameOrigin(url)) (cookies + proxyCookies).filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
        else emptyList()

    @Synchronized
    fun sessionToken(): String? = cookies.filter { it.name.endsWith(".session_token") }
        .takeIf { it.isNotEmpty() }
        ?.let { PREFIX + Json.encodeToString(SavedSession(origin.toString(), it.map(Cookie::toString))) }

    @Synchronized
    fun restore(token: String): Boolean {
        if (!isSession(token) || token.length > 16_384) return false
        val saved = runCatching { Json.decodeFromString<SavedSession>(token.removePrefix(PREFIX)) }.getOrNull()
            ?: return false
        if (saved.origin != origin.toString()) return false
        val encoded = saved.cookies
        if (encoded.size !in 1..2) return false
        val restored = encoded.map { Cookie.parse(origin, it) ?: return false }
        if (restored.any {
                it.name !in AUTH_COOKIES || !it.name.endsWith(".session_token") ||
                    !it.matches(origin) || it.expiresAt <= System.currentTimeMillis()
            }) return false
        cookies.clear()
        cookies.addAll(restored)
        return true
    }

    @Synchronized
    fun clear() = cookies.clear()

    private fun sameOrigin(url: HttpUrl): Boolean =
        url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port

    companion object {
        private const val PREFIX = "kuma3:"
        private val AUTH_COOKIES = setOf(
            "better-auth.session_token", "__Secure-better-auth.session_token",
            "better-auth.two_factor", "__Secure-better-auth.two_factor",
        )
        fun isSession(token: String): Boolean = token.startsWith(PREFIX)
    }
}
