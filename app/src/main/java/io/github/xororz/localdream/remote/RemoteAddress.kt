package io.github.xororz.localdream.remote

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Device link accepts a host with an optional port. Keep IPv6 brackets in authorities. */
data class RemoteAddress(val host: String, val port: Int = RemoteProtocol.CONTROL_PORT) {
    // Never resolve names to decide whether we can use the network. ADB reverse
    // and other loopback transports need no nearby-device permission.
    val isLoopback: Boolean = host.equals("localhost", ignoreCase = true) ||
        host == "[::1]" || isIpv4Loopback(host)

    override fun toString(): String = "$host:$port"

    companion object {
        private fun isIpv4Loopback(host: String): Boolean {
            if (!host.startsWith("127.")) return false
            val octets = host.split('.')
            return octets.size == 4 && octets.all {
                val value = it.toIntOrNull()
                value != null && value in 0..255 && value.toString() == it
            }
        }

        fun parse(input: String): RemoteAddress? {
            val value = input.trim()
            if (value.isEmpty() || value.any { it in "/\\?#@%" }) return null
            val authority = if (!value.startsWith("[") && value.count { it == ':' } > 1) "[$value]" else value
            if (authority.endsWith(':')) return null
            val hasPort = ':' in authority.substringAfterLast(']')
            val url = "http://$authority".toHttpUrlOrNull() ?: return null
            val host = if (':' in url.host) "[${url.host}]" else url.host
            return RemoteAddress(host, if (hasPort) url.port else RemoteProtocol.CONTROL_PORT)
        }
    }
}
