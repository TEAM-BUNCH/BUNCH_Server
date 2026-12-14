package com.bunch.global.security

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.ResponseCookie
import org.springframework.stereotype.Component

/**
 * The cookie that carries the session token of BUNCH Admin. The browser keeps it out of reach of scripts (HttpOnly)
 * and sends it to the API by itself. It is a session cookie: the end of a session is decided by the session store.
 */
@Component
class AdminSessionCookie(
    @Value("\${admin.cookie.secure:true}")
    private val secure: Boolean
) {
    /** The `Set-Cookie` value that stores the token. */
    fun issue(token: String): String = build(token, maxAgeSeconds = null)

    /** The `Set-Cookie` value that makes the browser forget the cookie. */
    fun clear(): String = build("", maxAgeSeconds = 0)

    /** The token the request carries, or null. */
    fun read(request: HttpServletRequest): String? =
        request.cookies
            ?.firstOrNull { it.name == NAME }
            ?.value
            ?.takeIf { it.isNotEmpty() }

    private fun build(
        value: String,
        maxAgeSeconds: Long?
    ): String {
        val cookie = ResponseCookie.from(NAME, value)
            .httpOnly(true)
            .secure(secure)
            .sameSite(SAME_SITE)
            .path("/")
        maxAgeSeconds?.let { cookie.maxAge(it) }
        return cookie.build().toString()
    }

    companion object {
        const val NAME = "bunch_admin_session"

        // The admin site calls the API from the same site only, so the cookie never has to travel across sites.
        private const val SAME_SITE = "Strict"
    }
}
