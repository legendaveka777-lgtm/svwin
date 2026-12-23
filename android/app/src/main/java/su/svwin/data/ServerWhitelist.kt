package su.svwin.data

/**
 * Whitelist («белый список») servers of a subscription.
 *
 * Some providers keep a few servers on a whitelist with hard traffic limits:
 * they are the only ones that still work when the network blocks everything
 * else, or on a mobile link where nothing else answers. A server belongs to
 * the whitelist when its visible name or tag contains one of the markers the
 * user configured (comma-separated, case-insensitive, emoji allowed).
 *
 * Matching deliberately reads only [SubscriptionOutbound.name] and
 * [SubscriptionOutbound.tag], never [SubscriptionOutbound.raw]: the raw
 * outbound JSON carries addresses, UUIDs and keys, and a marker that happens
 * to match a fragment of a secret must never classify a server.
 */
object ServerWhitelist {

    /**
     * White flag emoji - the marker the reference provider puts in the names
     * of its whitelist servers (e.g. `🇷🇺🏳️ 1 - Россия 21.09/200.00 GB`).
     * Stored with the emoji presentation selector (U+FE0F); matching strips
     * variation selectors, so a plain `🏳` matches too.
     */
    const val DEFAULT_MARKER = "\uD83C\uDFF3\uFE0F" // 🏳️

    /** U+FE0E/U+FE0F only choose how an emoji is drawn: 🏳 and 🏳️ are the same flag. */
    private val VARIATION_SELECTORS = Regex("[\uFE0E\uFE0F]")

    /**
     * Markers of the stored comma-separated setting: trimmed, normalized and
     * deduplicated. Empty entries (a trailing comma, a blank field) are
     * dropped, so an empty list means "no server is a whitelist server".
     */
    fun parse(stored: String): List<String> = stored
        .split(',')
        .map(::normalize)
        .filter { it.isNotEmpty() }
        .distinct()

    /** Case- and variation-selector-insensitive form used for matching. */
    fun normalize(text: String): String =
        VARIATION_SELECTORS.replace(text, "").trim().lowercase()

    /**
     * Whether [server]'s visible name or tag contains any of [markers].
     * Markers are normalized here as well, so a raw stored value works
     * without going through [parse]. An empty marker list classifies nothing.
     */
    fun matches(server: SubscriptionOutbound, markers: List<String>): Boolean {
        if (markers.isEmpty()) return false
        val visible = normalize(
            listOfNotNull(server.name, server.tag).joinToString("\n"),
        )
        return markers.any { marker ->
            val normalized = normalize(marker)
            normalized.isNotEmpty() && visible.contains(normalized)
        }
    }

    /**
     * Splits [servers] for auto mode: [Pools.normal] is tried first,
     * [Pools.whitelist] only as the last resort. A disabled toggle or a blank
     * marker keeps every server in the normal pool - the pre-whitelist
     * behaviour.
     */
    fun split(
        servers: List<SubscriptionOutbound>,
        marker: String,
        lastResort: Boolean,
    ): Pools {
        val markers = if (lastResort) parse(marker) else emptyList()
        if (markers.isEmpty()) return Pools(normal = servers, whitelist = emptyList())
        val normal = ArrayList<SubscriptionOutbound>(servers.size)
        val whitelist = ArrayList<SubscriptionOutbound>()
        servers.forEach { server ->
            if (matches(server, markers)) whitelist += server else normal += server
        }
        return Pools(normal = normal, whitelist = whitelist)
    }

    /** The two auto-selection pools; either may be empty. */
    data class Pools(
        val normal: List<SubscriptionOutbound>,
        val whitelist: List<SubscriptionOutbound>,
    ) {
        /**
         * Every server in one pool: normal first, whitelist after. Used on
         * cellular when the whitelist is not a last resort there
         * ([AppSettings.whitelistOnMobile]): all servers compete together.
         */
        fun combined(): List<SubscriptionOutbound> = normal + whitelist
    }
}

/** [ServerWhitelist.split] with this settings' marker and toggle. */
fun AppSettings.whitelistPools(servers: List<SubscriptionOutbound>): ServerWhitelist.Pools =
    ServerWhitelist.split(servers, whitelistMarker, whitelistLastResort)

/** Markers this settings classifies servers with, for the list badges and ping sort. */
fun AppSettings.whitelistMarkers(): List<String> = ServerWhitelist.parse(whitelistMarker)

/**
 * Markers the auto-selection treats as last resort: empty when the toggle is
 * off, so the whitelist is then just another group of servers.
 */
fun AppSettings.lastResortMarkers(): List<String> =
    if (whitelistLastResort) whitelistMarkers() else emptyList()
