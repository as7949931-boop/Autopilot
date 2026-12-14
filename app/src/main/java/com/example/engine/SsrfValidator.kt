package com.example.engine

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class UrlValidationResult(
  val originalUrl: String,
  val normalizedUrl: String?,
  val valid: Boolean,
  val reason: String?,
  val resolvedIps: List<String> = emptyList(),
)

object SsrfValidator {
  private val blockedHostnames =
    setOf(
      "localhost",
      "localhost.localdomain",
      "ip6-localhost",
      "ip6-loopback",
      "metadata.google.internal",
      "metadata",
      "169.254.169.254",
      "100.100.100.200",
    )

  suspend fun validateUrl(rawUrl: String): UrlValidationResult =
    withContext(Dispatchers.IO) {
      val trimmed = rawUrl.trim()
      if (trimmed.isEmpty()) {
        return@withContext UrlValidationResult(rawUrl, null, false, "URL cannot be empty.")
      }

      val uri =
        try {
          URI(trimmed)
        } catch (e: Exception) {
          return@withContext UrlValidationResult(
            rawUrl,
            null,
            false,
            "Malformed URL: ${e.message ?: "invalid syntax"}",
          )
        }

      val scheme = uri.scheme?.lowercase()
      if (scheme != "http" && scheme != "https") {
        return@withContext UrlValidationResult(
          rawUrl,
          null,
          false,
          "Only HTTP and HTTPS protocols are permitted.",
        )
      }

      if (!uri.rawUserInfo.isNullOrEmpty()) {
        return@withContext UrlValidationResult(
          rawUrl,
          null,
          false,
          "Embedded credentials in URLs are blocked for security.",
        )
      }

      val host = uri.host?.lowercase()?.trimEnd('.')
      if (host.isNullOrBlank()) {
        return@withContext UrlValidationResult(rawUrl, null, false, "URL must include a valid host.")
      }

      if (
        host in blockedHostnames ||
          host.endsWith(".localhost") ||
          host.endsWith(".local") ||
          host.endsWith(".internal")
      ) {
        return@withContext UrlValidationResult(
          rawUrl,
          null,
          false,
          "Blocked local or cloud metadata hostname: $host",
        )
      }

      // Check literal IP before DNS or resolve DNS
      val addresses =
        try {
          InetAddress.getAllByName(host)
        } catch (e: Exception) {
          return@withContext UrlValidationResult(
            rawUrl,
            null,
            false,
            "DNS resolution failed for $host: ${e.message ?: "unknown host"}",
          )
        }

      if (addresses.isEmpty()) {
        return@withContext UrlValidationResult(rawUrl, null, false, "No DNS records found for $host.")
      }

      val resolvedList = mutableListOf<String>()
      for (addr in addresses) {
        val ipStr = addr.hostAddress ?: continue
        resolvedList.add(ipStr)
        val blockReason = checkRestrictedAddress(addr)
        if (blockReason != null) {
          return@withContext UrlValidationResult(
            rawUrl,
            null,
            false,
            "Blocked destination ($ipStr): $blockReason",
            resolvedList,
          )
        }
      }

      val normalized = uri.normalize().toString()
      UrlValidationResult(
        originalUrl = rawUrl,
        normalizedUrl = normalized,
        valid = true,
        reason = null,
        resolvedIps = resolvedList,
      )
    }

  private fun checkRestrictedAddress(addr: InetAddress): String? {
    if (addr.isAnyLocalAddress) return "Unspecified / wildcard address is not allowed."
    if (addr.isLoopbackAddress) return "Loopback address is blocked."
    if (addr.isLinkLocalAddress) return "Link-local / cloud metadata range is blocked."
    if (addr.isSiteLocalAddress) return "Private network address is blocked."
    if (addr.isMulticastAddress) return "Multicast address is blocked."

    when (addr) {
      is Inet4Address -> {
        val b = addr.address
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        // 0.0.0.0/8
        if (o0 == 0) return "Reserved 0.0.0.0/8 range is blocked."
        // 10.0.0.0/8
        if (o0 == 10) return "Private 10.0.0.0/8 range is blocked."
        // 100.64.0.0/10 (Carrier-grade NAT)
        if (o0 == 100 && o1 in 64..127) return "Shared CGNAT 100.64.0.0/10 range is blocked."
        // 127.0.0.0/8
        if (o0 == 127) return "Loopback 127.0.0.0/8 range is blocked."
        // 169.254.0.0/16
        if (o0 == 169 && o1 == 254) return "Link-local / metadata 169.254.0.0/16 range is blocked."
        // 172.16.0.0/12
        if (o0 == 172 && o1 in 16..31) return "Private 172.16.0.0/12 range is blocked."
        // 192.0.0.0/24, 192.0.2.0/24, 192.168.0.0/16
        if (o0 == 192 && o1 == 168) return "Private 192.168.0.0/16 range is blocked."
        if (o0 == 192 && o1 == 0) return "Reserved 192.0.0.0/16 range is blocked."
        // 198.18.0.0/15 (Benchmarking)
        if (o0 == 198 && (o1 == 18 || o1 == 19)) return "Benchmarking 198.18.0.0/15 range is blocked."
        // >= 224.0.0.0 (Multicast / Reserved)
        if (o0 >= 224) return "Reserved / multicast IPv4 range is blocked."
      }
      is Inet6Address -> {
        val b = addr.address
        val first = b[0].toInt() and 0xFF
        // fc00::/7 Unique local address
        if ((first and 0xFE) == 0xFC) return "Unique local IPv6 (fc00::/7) is blocked."
        // fe80::/10 Link-local
        if (first == 0xFE && ((b[1].toInt() and 0xC0) == 0x80)) {
          return "Link-local IPv6 (fe80::/10) is blocked."
        }
      }
    }
    return null
  }
}
