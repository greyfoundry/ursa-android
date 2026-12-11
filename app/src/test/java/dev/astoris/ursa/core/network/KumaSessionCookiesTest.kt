package dev.astoris.ursa.core.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class KumaSessionCookiesTest {
    private val origin = "https://kuma.example/".toHttpUrl()

    @Test fun preservesAccessProxyCookiesAlongsideTheServerSessionWithoutPersistingThemTwice() {
        val jar = KumaSessionCookies(origin, "proxy_access=proxy-secret; better-auth.session_token=untrusted")
        jar.saveFromResponse(origin, listOf(Cookie.parse(origin,
            "better-auth.session_token=server-secret; Path=/; Secure; HttpOnly")!!))
        val sent = jar.loadForRequest(origin).associate { it.name to it.value }
        assertEquals("proxy-secret", sent["proxy_access"])
        assertEquals("server-secret", sent["better-auth.session_token"])
        assertFalse(jar.sessionToken()!!.contains("proxy-secret"))
        assertTrue(jar.loadForRequest("https://other.example/".toHttpUrl()).isEmpty())
    }

    @Test fun persistsOnlySessionAndScopesItToTheConnectionOrigin() {
        val jar = KumaSessionCookies(origin)
        jar.saveFromResponse(origin, listOf(
            Cookie.parse(origin, "better-auth.session_token=secret; Path=/; HttpOnly; Secure")!!,
            Cookie.parse(origin, "better-auth.two_factor=challenge; Path=/; HttpOnly; Secure")!!,
            Cookie.parse(origin, "unrelated=ignore; Path=/")!!,
        ))
        val token = jar.sessionToken()!!
        assertFalse(token.contains("challenge"))
        assertFalse(token.contains("unrelated"))
        val restored = KumaSessionCookies(origin)
        assertTrue(restored.restore(token))
        assertEquals(1, restored.loadForRequest(origin).size)
        assertTrue(restored.loadForRequest("https://other.example/".toHttpUrl()).isEmpty())
        assertTrue(restored.loadForRequest("http://kuma.example/".toHttpUrl()).isEmpty())
        assertTrue(restored.loadForRequest("https://kuma.example:8443/".toHttpUrl()).isEmpty())
        assertFalse(KumaSessionCookies("https://other.example/".toHttpUrl()).restore(token))
        restored.clear()
        assertNull(restored.sessionToken())
    }

    @Test fun rejectsMalformedForeignExpiredAndOversizedTokens() {
        val jar = KumaSessionCookies(origin)
        listOf(
            "legacy.jwt", "kuma3:invalid", "kuma3:[]", "kuma3:${"x".repeat(16_384)}",
            """kuma3:{"origin":"https://kuma.example/","cookies":["better-auth.session_token=secret; Domain=other.example; Path=/"]}""",
            """kuma3:{"origin":"https://kuma.example/","cookies":["better-auth.session_token=secret; Max-Age=0; Path=/"]}""",
            """kuma3:{"origin":"https://kuma.example/","cookies":["unrelated=secret; Path=/"]}""",
        ).forEach { assertFalse(it.take(40), jar.restore(it)) }
    }
}
