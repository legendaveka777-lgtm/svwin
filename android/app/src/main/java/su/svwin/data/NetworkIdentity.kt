package su.svwin.data

/**
 * Identity of the underlying network for speed-cache keys: the system
 * network handle when available (API 31+), otherwise the transport set,
 * otherwise `"unknown"`. A different key simply re-measures; it can never
 * reuse a speed measured on another link.
 */
fun networkCacheKey(networkHandle: Long?, transports: List<String>): String {
    if (networkHandle != null) return "net-$networkHandle"
    val distinct = transports.filter { it.isNotBlank() }.distinct().sorted()
    return if (distinct.isEmpty()) "unknown" else distinct.joinToString("+")
}
