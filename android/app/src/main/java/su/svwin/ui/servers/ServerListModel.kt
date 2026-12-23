package su.svwin.ui.servers

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import su.svwin.data.OutboundEndpoint
import su.svwin.data.ServerOrder
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionRecord
import su.svwin.vpn.VpnStatus

/** What a server row shows: flag, human name and protocol. */
@Immutable
data class ServerDisplay(
    val name: String,
    val flag: String?,
    val protocol: String,
)

/** Result of one latency probe. */
sealed interface PingState {
    /** Not measured yet. */
    data object Idle : PingState

    /** A probe is in flight. */
    data object Checking : PingState

    /** This build's native library has no `ping` symbol. */
    data object Unavailable : PingState

    /**
     * Round-trip time in milliseconds: the realistic probe when it answered,
     * otherwise the TCP baseline. [tcpMs] is the plain TCP handshake when it
     * was measured too, and [realFailure] says why the realistic probe was
     * skipped or failed while the TCP baseline answered.
     */
    data class Ok(
        val ms: Long,
        val tcpMs: Long? = null,
        val realFailure: PingFailure? = null,
        /**
         * Raw TCP handshake samples behind [tcpMs] (see [aggregateTcpSamples]):
         * their spread is the jitter the rating penalises. Empty for a single
         * handshake or a native report, which carries no samples.
         */
        val tcpSamples: List<Long> = emptyList(),
    ) : PingState {
        /**
         * True when [ms] is the through-tunnel latency (a real HTTP answer).
         * False means only the TCP handshake answered: it is a fallback label,
         * never the primary ping.
         */
        val isReal: Boolean get() = realFailure == null

        /**
         * Server round trip: the TCP handshake when it was measured,
         * otherwise [ms] (a TCP-only answer is already the handshake, and a
         * real answer without a baseline is the best number left). This is
         * the stable value the UI shows first and the ping ordering ranks by.
         */
        val rttMs: Long get() = tcpMs ?: ms

        /**
         * Latency through the tunnel (dial + TLS/REALITY handshake + HTTP), or
         * `null` when the real probe did not answer. It measures how long the
         * tunnel takes to open, not the server's round trip.
         */
        val tunnelMs: Long? get() = if (isReal) ms else null
    }

    /** The probe ran but did not produce a latency. */
    data class Failed(val reason: PingFailure) : PingState
}

enum class PingFailure {
    TIMEOUT,
    ERROR,

    /** This build cannot open the outbound (WireGuard, Hysteria2, ...). */
    UNSUPPORTED,

    /** The outbound has no host:port to probe. */
    NO_ENDPOINT,

    /** No outbound JSON (or an older core): only the TCP handshake was measured. */
    NOT_PROBED,
}

/**
 * Stable identity of one server for ping bookkeeping: tag plus endpoint.
 *
 * Tags are unique only within one subscription: two subscriptions can both
 * contain a server named «Канада». Keying results by tag alone would then
 * attach one server's latency to the other after results arrive. The endpoint
 * is part of the identity, so the key does not depend on list order, sorting
 * or filtering.
 */
fun pingKey(outbound: SubscriptionOutbound): String {
    val endpoint = OutboundEndpoint.format(outbound.raw)
    return if (endpoint == null) outbound.tag else "${outbound.tag}@$endpoint"
}

/** Ping of [outbound]: the stable key first, the plain tag for older states. */
fun pingStateFor(outbound: SubscriptionOutbound, pings: Map<String, PingState>): PingState =
    pings[pingKey(outbound)] ?: pings[outbound.tag] ?: PingState.Idle

/**
 * One server with everything the ranking needs, resolved once: sorting inside
 * a comparator would re-read the outbound JSON on every comparison.
 */
private data class RankedServer(
    val server: SubscriptionOutbound,
    val rating: ServerRating,
    val real: Boolean,
    val whitelist: Boolean,
    val index: Int,
)

private fun rankedServer(
    server: SubscriptionOutbound,
    state: PingState,
    index: Int,
    whitelist: Boolean = false,
): RankedServer = RankedServer(
    server = server,
    rating = ServerRating.compute(state),
    real = state is PingState.Ok && state.isReal,
    whitelist = whitelist,
    index = index,
)

/** Rating order inside one group: real-first, score, RTT, input index, tag. */
private val SERVER_RANKING: Comparator<RankedServer> =
    Comparator<RankedServer> { a, b ->
        ServerRating.compareForRanking(
            a.rating.score, a.real, a.rating.rttMs, a.index,
            b.rating.score, b.real, b.rating.rttMs, b.index,
        )
    }.thenBy { it.server.tag }

/**
 * Failover plan order: the first (selected) server stays first - the user
 * chose it - and the rest is ranked when [order] is [ServerOrder.PING]
 * (see [sortServersByPing]). Unmeasured, failed and checking servers keep the
 * list order after every measured one, so a ping run can never drop a server
 * from the plan.
 */
fun orderFailoverServers(
    servers: List<SubscriptionOutbound>,
    order: ServerOrder,
    pings: Map<String, PingState>,
): List<SubscriptionOutbound> {
    if (order != ServerOrder.PING || servers.size <= 2) return servers
    val rest = servers.drop(1)
        .mapIndexed { index, server -> rankedServer(server, pingStateFor(server, pings), index) }
        .sortedWith(SERVER_RANKING)
        .map { it.server }
    return listOf(servers.first()) + rest
}

/** Which text the latency chip shows; keeps the TCP fallback explicit. */
enum class PingChipLabel {
    REAL,
    REAL_WITH_TCP,
    TCP_ONLY,
    TIMEOUT,
    ERROR,
    UNSUPPORTED,
    NO_ENDPOINT,
    UNAVAILABLE,
    CHECKING,
    IDLE,
}

/** Classifies [state] for the chip; a TCP-only answer is never labelled real. */
fun pingChipLabel(state: PingState): PingChipLabel = when (state) {
    is PingState.Ok -> when {
        !state.isReal -> PingChipLabel.TCP_ONLY
        state.tcpMs != null -> PingChipLabel.REAL_WITH_TCP
        else -> PingChipLabel.REAL
    }

    is PingState.Failed -> when (state.reason) {
        PingFailure.TIMEOUT -> PingChipLabel.TIMEOUT
        PingFailure.ERROR -> PingChipLabel.ERROR
        PingFailure.UNSUPPORTED -> PingChipLabel.UNSUPPORTED
        PingFailure.NO_ENDPOINT -> PingChipLabel.NO_ENDPOINT
        // No baseline either: there is nothing to show as a TCP fallback.
        PingFailure.NOT_PROBED -> PingChipLabel.ERROR
    }

    PingState.Unavailable -> PingChipLabel.UNAVAILABLE
    PingState.Checking -> PingChipLabel.CHECKING
    PingState.Idle -> PingChipLabel.IDLE
}

/**
 * Parses the display name and country flag of a server.
 *
 * The name comes from the raw record's `name` when present, otherwise from
 * the (deduplicated) tag. A flag emoji already present in the name is reused;
 * otherwise a country code/name is recognised. Pure JVM code for unit tests.
 */
object ServerDisplayParser {

    fun parse(outbound: SubscriptionOutbound): ServerDisplay = parse(
        tag = outbound.tag,
        name = outbound.name,
        protocol = outbound.protocol,
        raw = outbound.raw,
    )

    fun parse(tag: String, protocol: String, raw: JSONObject?): ServerDisplay =
        parse(tag = tag, name = null, protocol = protocol, raw = raw)

    /**
     * [name] is the core-provided display name; the raw record's `name` is a
     * fallback for older payloads, and the tag is the last resort.
     */
    fun parse(tag: String, name: String?, protocol: String, raw: JSONObject?): ServerDisplay {
        val source = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: raw?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: tag.trim()
        val flag = CountryFlags.extract(source)
        val displayName = if (flag != null) {
            source.replace(flag, "").trim(' ', '-', '|', '·', '/')
        } else {
            source
        }
        return ServerDisplay(
            name = displayName.ifEmpty { tag.trim().ifEmpty { protocol.uppercase() } },
            flag = flag,
            protocol = protocol.uppercase(),
        )
    }
}

/** Country flag lookup: emoji flag in the name, country name or ISO code. */
object CountryFlags {

    private val isoCodes = setOf(
        "AE", "AM", "AR", "AT", "AU", "AZ", "BD", "BE", "BG", "BR", "BY", "CA", "CH",
        "CL", "CO", "CR", "CY", "CZ", "DE", "DK", "DO", "EC", "EE", "EG", "ES", "FI",
        "FR", "GB", "GE", "GR", "GT", "HK", "HR", "HU", "ID", "IE", "IL", "IN", "IR",
        "IS", "IT", "JP", "KE", "KR", "KW", "KZ", "LK", "LT", "LU", "LV", "MA", "MD",
        "MT", "MX", "MY", "NG", "NL", "NO", "NZ", "PA", "PE", "PH", "PK", "PL", "PR",
        "PT", "QA", "RO", "RS", "RU", "SA", "SE", "SG", "SI", "SK", "TH", "TR", "TW",
        "UA", "US", "UY", "UZ", "VE", "VN", "ZA",
    )

    private val countryNames = mapOf(
        "netherlands" to "NL", "нидерланды" to "NL", "holland" to "NL",
        "germany" to "DE", "германия" to "DE", "deutschland" to "DE",
        "united states" to "US", "usa" to "US", "сша" to "US", "america" to "US",
        "united kingdom" to "GB", "britain" to "GB", "англия" to "GB",
        "великобритания" to "GB",
        "france" to "FR", "франция" to "FR",
        "sweden" to "SE", "швеция" to "SE",
        "finland" to "FI", "финляндия" to "FI",
        "norway" to "NO", "норвегия" to "NO",
        "denmark" to "DK", "дания" to "DK",
        "poland" to "PL", "польша" to "PL",
        "czech" to "CZ", "чехия" to "CZ",
        "austria" to "AT", "австрия" to "AT",
        "switzerland" to "CH", "швейцария" to "CH",
        "italy" to "IT", "италия" to "IT",
        "spain" to "ES", "испания" to "ES",
        "portugal" to "PT", "португалия" to "PT",
        "romania" to "RO", "румыния" to "RO",
        "turkey" to "TR", "турция" to "TR",
        "russia" to "RU", "россия" to "RU", "moscow" to "RU", "москва" to "RU",
        "ukraine" to "UA", "украина" to "UA",
        "kazakhstan" to "KZ", "казахстан" to "KZ",
        "japan" to "JP", "япония" to "JP",
        "korea" to "KR", "корея" to "KR",
        "singapore" to "SG", "сингапур" to "SG",
        "hong kong" to "HK", "гонконг" to "HK",
        "india" to "IN", "индия" to "IN",
        "australia" to "AU", "австралия" to "AU",
        "canada" to "CA", "канада" to "CA",
        "brazil" to "BR", "бразилия" to "BR",
        "argentina" to "AR", "аргентина" to "AR",
        "south africa" to "ZA", "юар" to "ZA",
        "uae" to "AE", "emirates" to "AE", "dubai" to "AE", "оаэ" to "AE",
        "israel" to "IL", "израиль" to "IL",
        "lithuania" to "LT", "литва" to "LT",
        "latvia" to "LV", "латвия" to "LV",
        "estonia" to "EE", "эстония" to "EE",
        "moldova" to "MD", "молдова" to "MD",
        "georgia" to "GE", "грузия" to "GE",
        "armenia" to "AM", "армения" to "AM",
        "belgium" to "BE", "бельгия" to "BE",
        "ireland" to "IE", "ирландия" to "IE",
        "iceland" to "IS", "исландия" to "IS",
        "hungary" to "HU", "венгрия" to "HU",
        "bulgaria" to "BG", "болгария" to "BG",
        "greece" to "GR", "греция" to "GR",
        "serbia" to "RS", "сербия" to "RS",
        "croatia" to "HR", "хорватия" to "HR",
        "slovakia" to "SK", "словакия" to "SK",
        "slovenia" to "SI", "словения" to "SI",
        "luxembourg" to "LU", "люксембург" to "LU",
        "mexico" to "MX", "мексика" to "MX",
        "chile" to "CL", "чили" to "CL",
        "indonesia" to "ID", "индонезия" to "ID",
        "thailand" to "TH", "таиланд" to "TH",
        "vietnam" to "VN", "вьетнам" to "VN",
        "malaysia" to "MY", "малайзия" to "MY",
        "philippines" to "PH", "филиппины" to "PH",
        "taiwan" to "TW", "тайвань" to "TW",
        "new zealand" to "NZ", "новая зеландия" to "NZ",
        "saudi" to "SA", "egypt" to "EG", "египет" to "EG",
        "nigeria" to "NG", "kenya" to "KE", "morocco" to "MA",
        "iran" to "IR", "pakistan" to "PK", "bangladesh" to "BD",
        "sri lanka" to "LK", "mongolia" to "MN",
        "uzbekistan" to "UZ", "azerbaijan" to "AZ",
        "belarus" to "BY", "беларусь" to "BY", "cyprus" to "CY", "malta" to "MT",
    )

    private val namesByLength = countryNames.entries.sortedByDescending { it.key.length }

    /** Returns the flag emoji for [name], or `null` when no country is recognised. */
    fun extract(name: String): String? {
        emojiFlag(name)?.let { return it }
        val lower = name.lowercase()
        namesByLength
            .firstOrNull { lower.contains(it.key) }
            ?.let { return flagFor(it.value) }
        name.split(NON_LETTERS)
            .firstOrNull { token -> token.length == 2 && token == token.uppercase() && token in isoCodes }
            ?.let { return flagFor(it) }
        return null
    }

    /** Generates the regional-indicator pair for a two-letter ISO code. */
    fun flagFor(code: String): String {
        val normalized = if (code.equals("UK", ignoreCase = true)) "GB" else code.uppercase()
        return normalized.map { letter ->
            String(Character.toChars(0x1F1E6 + (letter - 'A')))
        }.joinToString("")
    }

    private fun emojiFlag(text: String): String? {
        var index = 0
        while (index < text.length) {
            val first = text.codePointAt(index)
            val firstCount = Character.charCount(first)
            if (first in REGIONAL_INDICATORS) {
                val secondIndex = index + firstCount
                if (secondIndex < text.length) {
                    val second = text.codePointAt(secondIndex)
                    if (second in REGIONAL_INDICATORS) {
                        return String(Character.toChars(first)) + String(Character.toChars(second))
                    }
                }
            }
            index += firstCount
        }
        return null
    }

    private val REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF

    /** Compiled once: [extract] runs for every server row. */
    private val NON_LETTERS = Regex("[^A-Za-z]+")
}

/** One collapsible group of servers (a subscription). */
@Immutable
data class ServerGroup(
    val title: String?,
    val servers: List<SubscriptionOutbound>,
    /** Owner record id when several subscriptions share one list. */
    val id: String? = null,
) {
    /** Stable key for collapse state and lazy-list keys. */
    val key: String get() = id ?: title ?: ""
}

/**
 * A subscription title as shown: trimmed, or `null` when it is blank.
 * A missing title is a placeholder («Без названия», italic and gray), never
 * a name that looks real (D8).
 */
fun subscriptionTitle(title: String?): String? = title?.trim()?.takeIf { it.isNotEmpty() }

object ServerGroups {

    /**
     * Groups servers per subscription, preserving order and skipping empty
     * groups. [subscriptions] is `(title, servers)` per loaded subscription.
     */
    fun build(
        subscriptions: List<Pair<String?, List<SubscriptionOutbound>>>,
    ): List<ServerGroup> = subscriptions.mapNotNull { (title, servers) ->
        if (servers.isEmpty()) {
            null
        } else {
            ServerGroup(subscriptionTitle(title), servers)
        }
    }
}

/** Adds/removes a group title from the collapsed set. */
fun toggleCollapsed(collapsed: Set<String>, title: String): Set<String> =
    if (title in collapsed) collapsed - title else collapsed + title

/**
 * Sorts by the server rating ([ServerRating]), one order shared with auto
 * selection: a real answer before a TCP-only fallback, a measured server
 * before an unmeasured one, a higher score, a lower server RTT
 * ([PingState.Ok.rttMs], the stable handshake), then the list order and tag.
 *
 * The through-tunnel latency is deliberately not a ranking key: it contains
 * the TLS/REALITY handshake, which dominates it and makes the order jump
 * between runs (a 969 ms row next to a 83 ms TCP one is the same server).
 * Reachability filtering stays with [filterAvailableServers].
 *
 * [whitelistMarkers] (see [ServerWhitelist]) keeps the provider's whitelist
 * servers after every normal one: they have hard limits, so ping sorting must
 * not float them to the top. Within each group the ranking is unchanged; an
 * empty marker list sorts exactly as before.
 */
fun sortServersByPing(
    servers: List<SubscriptionOutbound>,
    pings: Map<String, PingState>,
    whitelistMarkers: List<String> = emptyList(),
): List<SubscriptionOutbound> = servers
    .mapIndexed { index, server ->
        rankedServer(
            server = server,
            state = pingStateFor(server, pings),
            index = index,
            whitelist = ServerWhitelist.matches(server, whitelistMarkers),
        )
    }
    .sortedWith(compareBy<RankedServer> { if (it.whitelist) 1 else 0 }.then(SERVER_RANKING))
    .map { it.server }

/** Keeps servers that answered or are still being probed. */
fun filterAvailableServers(
    servers: List<SubscriptionOutbound>,
    pings: Map<String, PingState>,
): List<SubscriptionOutbound> = servers.filter {
    when (pingStateFor(it, pings)) {
        is PingState.Ok, PingState.Checking -> true
        else -> false
    }
}

/** Applies the optional availability filter and ping sort. */
fun visibleServers(
    servers: List<SubscriptionOutbound>,
    pings: Map<String, PingState>,
    onlyAvailable: Boolean,
    sortByPing: Boolean,
    whitelistMarkers: List<String> = emptyList(),
): List<SubscriptionOutbound> {
    val filtered = if (onlyAvailable) filterAvailableServers(servers, pings) else servers
    return if (sortByPing) sortServersByPing(filtered, pings, whitelistMarkers) else filtered
}

/**
 * Case-insensitive search over what a server row shows: display name, country
 * flag, protocol, tag and endpoint. A blank query returns the list unchanged.
 */
fun searchServers(
    servers: List<SubscriptionOutbound>,
    query: String,
): List<SubscriptionOutbound> {
    val needle = query.trim()
    if (needle.isEmpty()) return servers
    return servers.filter { server ->
        val display = ServerDisplayParser.parse(server)
        display.name.contains(needle, ignoreCase = true) ||
            display.protocol.contains(needle, ignoreCase = true) ||
            server.tag.contains(needle, ignoreCase = true) ||
            server.name?.contains(needle, ignoreCase = true) == true ||
            display.flag?.contains(needle) == true ||
            OutboundEndpoint.format(server.raw)?.contains(needle, ignoreCase = true) == true
    }
}

/** Why the Connect button is blocked, if it is. */
enum class ConnectBlockReason {
    NO_SERVER,
    UNSUPPORTED_SERVER,
    CONNECTING,
    ALREADY_CONNECTED,
}

@Immutable
data class ConnectGuard(val enabled: Boolean, val block: ConnectBlockReason? = null)

/**
 * The Connect button is enabled only when a usable server is selected and no
 * connection attempt is already running. An error state stays retryable.
 */
fun connectGuard(selected: SubscriptionOutbound?, status: VpnStatus): ConnectGuard = when {
    // While connected the primary action is «disconnect», never a new attempt.
    status == VpnStatus.CONNECTED ->
        ConnectGuard(enabled = false, block = ConnectBlockReason.ALREADY_CONNECTED)

    selected == null -> ConnectGuard(enabled = false, block = ConnectBlockReason.NO_SERVER)
    selected.raw == null -> ConnectGuard(enabled = false, block = ConnectBlockReason.UNSUPPORTED_SERVER)
    status == VpnStatus.CONNECTING || status == VpnStatus.CHECKING ->
        ConnectGuard(enabled = false, block = ConnectBlockReason.CONNECTING)
    else -> ConnectGuard(enabled = true)
}

/** A server plus a lazy-list key that stays unique (and index-free) for duplicate tags. */
@Immutable
data class KeyedServer(val outbound: SubscriptionOutbound, val key: String)

/**
 * Keys are `identity#occurrence`, where the identity is [pingKey] (tag plus
 * endpoint). Unlike a plain tag#index they stay attached to the same server
 * when the list is re-sorted or filtered; only byte-identical entries share a
 * key and they are interchangeable.
 */
fun keyedServers(servers: List<SubscriptionOutbound>): List<KeyedServer> {
    val seen = HashMap<String, Int>(servers.size)
    return servers.map { server ->
        val identity = pingKey(server)
        val occurrence = seen.getOrDefault(identity, 0)
        seen[identity] = occurrence + 1
        KeyedServer(server, "$identity#$occurrence")
    }
}

/** Maps a native RTT (negative = no answer) to a UI state. */
fun pingStateFromNative(ms: Long): PingState =
    if (ms >= 0) {
        // TCP handshake only: there is no HTTP answer through the tunnel.
        PingState.Ok(ms, realFailure = PingFailure.NOT_PROBED)
    } else {
        PingState.Failed(PingFailure.TIMEOUT)
    }

/**
 * Maps `pingReal` JSON (`{tcp_ms, real_ms, error, error_kind}`) to a UI state.
 *
 * [PingState.Ok.ms] keeps the old meaning - the realistic latency when it
 * answered, otherwise the TCP baseline - and [PingState.Ok.tcpMs] keeps the
 * handshake when it differs. Read [PingState.Ok.rttMs] for the server round
 * trip and [PingState.Ok.tunnelMs] for the through-tunnel time: they are
 * different quantities and the old single number mixed them.
 *
 * When the real probe failed the TCP baseline keeps the server sortable,
 * filterable and visible, and [PingState.Ok.realFailure] records why so the
 * row does not pretend the real probe answered.
 */
fun pingStateFromReal(json: String): PingState {
    val report = runCatching { JSONObject(json) }.getOrNull()
        ?: return PingState.Failed(PingFailure.ERROR)
    val tcp = report.optLong("tcp_ms", -1)
    val real = report.optLong("real_ms", -1)
    val error = report.optString("error").takeIf { it.isNotEmpty() && it != "null" }
    val realFailure = if (real >= 0) {
        null
    } else {
        pingFailureFromNative(report.errorKind(), hasError = error != null)
    }
    val primary = if (real >= 0) real else tcp
    return if (primary >= 0) {
        PingState.Ok(
            ms = primary,
            tcpMs = tcp.takeIf { it >= 0 && it != primary },
            realFailure = realFailure,
        )
    } else {
        PingState.Failed(realFailure ?: PingFailure.TIMEOUT)
    }
}

/**
 * Maps the native `error_kind` field of a failed real probe. Older reports
 * carry no kind: an error text means a failure, silence means a timeout.
 */
private fun pingFailureFromNative(kind: String?, hasError: Boolean): PingFailure = when (kind) {
    "timeout" -> PingFailure.TIMEOUT
    "unsupported" -> PingFailure.UNSUPPORTED
    "blocked", "error" -> PingFailure.ERROR
    "not_probed" -> PingFailure.NOT_PROBED
    else -> if (hasError) PingFailure.ERROR else PingFailure.TIMEOUT
}

/** `error_kind` as a Kotlin value; `""`/`"null"` mean "no kind". */
private fun JSONObject.errorKind(): String? =
    optString("error_kind").takeIf { it.isNotEmpty() && it != "null" }

/**
 * The subscription the quick picker shows: the one the user tapped in the
 * sheet, falling back to the active record, then to the first saved one.
 * `null` only when nothing is saved, so a stale id never hides the list.
 */
fun pickerSubscription(
    records: List<SubscriptionRecord>,
    selectedId: String?,
    activeId: String?,
): SubscriptionRecord? = records.firstOrNull { it.id == selectedId }
    ?: records.firstOrNull { it.id == activeId }
    ?: records.firstOrNull()

/**
 * Speed of [outbound] as the rows show it: the stable [pingKey] first, the
 * plain tag for older states. Same lookup as [ServerRow], shared with the
 * quick picker so both lists agree.
 */
fun speedFor(outbound: SubscriptionOutbound, speeds: Map<String, Double>): Double? =
    speeds[pingKey(outbound)] ?: speeds[outbound.tag]

/**
 * One-decimal Mbps value (`12.3`), or `null` when no probe answered yet.
 * The unit stays in the string resource so ru/en keep their own wording.
 */
fun speedMbpsValue(mbps: Double?): String? = mbps?.let(::formatSpeedMbps)

