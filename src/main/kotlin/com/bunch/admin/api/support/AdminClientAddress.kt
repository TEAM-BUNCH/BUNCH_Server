package com.bunch.admin.api.support

import jakarta.servlet.http.HttpServletRequest
import java.net.InetAddress

/**
 * The address a login is counted for. The server is behind a Tunnel in a private network, which gives the address of
 * the caller in `CF-Connecting-IP`. Other forwarding headers can be written by the caller and are not read, and the
 * header is not read either when the request did not come from the private network.
 */
object AdminClientAddress {
    private const val TUNNEL_HEADER = "CF-Connecting-IP"
    private const val MAX_LENGTH = 64
    private val IP_LITERAL = Regex("[0-9a-fA-F:.]+")

    fun of(request: HttpServletRequest): String {
        val remote = request.remoteAddr
        if (!isPrivate(remote)) return remote

        return request.getHeader(TUNNEL_HEADER)
            ?.trim()
            ?.takeIf { it.length <= MAX_LENGTH && IP_LITERAL.matches(it) }
            ?: remote
    }

    // The remote address is always a literal, so no name is looked up.
    private fun isPrivate(address: String): Boolean {
        if (!IP_LITERAL.matches(address)) return false
        val parsed = InetAddress.getByName(address)
        val uniqueLocal = parsed.address.size == 16 && (parsed.address[0].toInt() and 0xfe) == 0xfc
        return parsed.isLoopbackAddress || parsed.isSiteLocalAddress || parsed.isLinkLocalAddress || uniqueLocal
    }
}
