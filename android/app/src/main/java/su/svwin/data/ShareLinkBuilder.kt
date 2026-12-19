package su.svwin.data

import java.net.URLEncoder
import kotlin.io.encoding.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds a standard share link from the normalized Xray outbound JSON that
 * the core returns for every subscription entry (`contracts/jni.md`).
 *
 * This is the inverse of the Rust share-link parser for the schemes the app
 * can display. Unknown protocols return `null`: exporting them would need a
 * link format the other clients do not understand.
 */
object ShareLinkBuilder {

    fun fromOutbound(raw: JSONObject?): String? {
        if (raw == null) return null
        val tag = raw.optString("tag")
        return when (raw.optString("protocol").lowercase()) {
            "vless" -> vless(raw, tag)
            "vmess" -> vmess(raw, tag)
            "trojan" -> trojan(raw, tag)
            "shadowsocks", "ss" -> shadowsocks(raw, tag)
            else -> null
        }
    }

    private fun vless(raw: JSONObject, tag: String): String? {
        val vnext = raw.firstObject("settings", "vnext") ?: return null
        val user = vnext.firstObject("users") ?: return null
        val host = vnext.optString("address")
        val port = vnext.optInt("port")
        val uuid = user.optString("id")
        if (host.isEmpty() || port !in 1..65535 || uuid.isEmpty()) return null
        val params = commonParams(raw, "tcp")
        params["encryption"] = user.optString("encryption").ifEmpty { "none" }
        user.optString("flow").takeIf { it.isNotEmpty() }?.let { params["flow"] = it }
        return build("vless", "$uuid@${authority(host, port)}", params, tag)
    }

    private fun trojan(raw: JSONObject, tag: String): String? {
        val server = raw.firstObject("settings", "servers") ?: return null
        val host = server.optString("address")
        val port = server.optInt("port")
        val password = server.optString("password")
        if (host.isEmpty() || port !in 1..65535 || password.isEmpty()) return null
        val params = commonParams(raw, "tcp")
        return build("trojan", "${percentEncode(password)}@${authority(host, port)}", params, tag)
    }

    private fun shadowsocks(raw: JSONObject, tag: String): String? {
        val server = raw.firstObject("settings", "servers") ?: return null
        val host = server.optString("address")
        val port = server.optInt("port")
        val method = server.optString("method")
        val password = server.optString("password")
        if (host.isEmpty() || port !in 1..65535 || method.isEmpty() || password.isEmpty()) return null
        val userInfo = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode("$method:$password".toByteArray(Charsets.UTF_8))
        val params = linkedMapOf<String, String>()
        server.optString("plugin").takeIf { it.isNotEmpty() }?.let { params["plugin"] = it }
        return build("ss", "$userInfo@${authority(host, port)}", params, tag)
    }

    private fun vmess(raw: JSONObject, tag: String): String? {
        val vnext = raw.firstObject("settings", "vnext") ?: return null
        val user = vnext.firstObject("users") ?: return null
        val host = vnext.optString("address")
        val port = vnext.optInt("port")
        val uuid = user.optString("id")
        if (host.isEmpty() || port !in 1..65535 || uuid.isEmpty()) return null
        val stream = raw.optJSONObject("streamSettings")
        val network = stream?.optString("network").orEmpty().ifEmpty { "tcp" }
        val security = stream?.optString("security").orEmpty()
        val tls = stream?.optJSONObject("tlsSettings")
        val ws = stream?.optJSONObject("wsSettings")
        val json = JSONObject().apply {
            put("v", "2")
            put("ps", tag)
            put("add", host)
            put("port", port.toString())
            put("id", uuid)
            put("aid", user.optInt("alterId", 0).toString())
            put("scy", user.optString("security").ifEmpty { "auto" })
            put("net", network)
            put("type", "none")
            ws?.optString("path")?.takeIf { it.isNotEmpty() }?.let { put("path", it) }
            ws?.optJSONObject("headers")?.optString("Host")?.takeIf { it.isNotEmpty() }
                ?.let { put("host", it) }
            if (security == "tls") {
                put("tls", "tls")
                tls?.optString("serverName")?.takeIf { it.isNotEmpty() }?.let { put("sni", it) }
            }
        }
        val encoded = Base64.encode(json.toString().toByteArray(Charsets.UTF_8))
        return "vmess://$encoded"
    }

    /**
     * Transport and security query parameters shared by the text schemes.
     * [defaultNetwork] keeps the parameter list small for plain TCP links.
     */
    private fun commonParams(raw: JSONObject, defaultNetwork: String): LinkedHashMap<String, String> {
        val params = linkedMapOf<String, String>()
        val stream = raw.optJSONObject("streamSettings") ?: return params
        val network = stream.optString("network").ifEmpty { defaultNetwork }
        if (network != defaultNetwork) params["type"] = network
        when (network) {
            "ws" -> stream.optJSONObject("wsSettings")?.let { ws ->
                ws.optString("path").takeIf { it.isNotEmpty() }?.let { params["path"] = it }
                ws.optJSONObject("headers")?.optString("Host")
                    ?.takeIf { it.isNotEmpty() }?.let { params["host"] = it }
            }

            "grpc" -> stream.optJSONObject("grpcSettings")?.optString("serviceName")
                ?.takeIf { it.isNotEmpty() }?.let { params["serviceName"] = it }

            "httpupgrade", "http", "xhttp" -> {
                val settings = stream.optJSONObject("${network}Settings")
                settings?.optString("host")?.takeIf { it.isNotEmpty() }
                    ?.let { params["host"] = it }
                settings?.optString("path")?.takeIf { it.isNotEmpty() }
                    ?.let { params["path"] = it }
                settings?.optString("mode")?.takeIf { it.isNotEmpty() && it != "auto" }
                    ?.let { params["mode"] = it }
            }
        }
        when (stream.optString("security")) {
            "tls" -> {
                params["security"] = "tls"
                val tls = stream.optJSONObject("tlsSettings")
                tls?.optString("serverName")?.takeIf { it.isNotEmpty() }
                    ?.let { params["sni"] = it }
                tls?.stringList("alpn")?.takeIf { it.isNotEmpty() }
                    ?.let { params["alpn"] = it.joinToString(",") }
                tls?.optString("fingerprint")?.takeIf { it.isNotEmpty() }
                    ?.let { params["fp"] = it }
                if (tls?.optBoolean("allowInsecure") == true) params["allowInsecure"] = "1"
            }

            "reality" -> {
                params["security"] = "reality"
                val reality = stream.optJSONObject("realitySettings")
                reality?.optString("serverName")?.takeIf { it.isNotEmpty() }
                    ?.let { params["sni"] = it }
                reality?.optString("publicKey")?.takeIf { it.isNotEmpty() }
                    ?.let { params["pbk"] = it }
                reality?.optString("shortId")?.takeIf { it.isNotEmpty() }
                    ?.let { params["sid"] = it }
                reality?.optString("fingerprint")?.takeIf { it.isNotEmpty() }
                    ?.let { params["fp"] = it }
                reality?.optString("spiderX")?.takeIf { it.isNotEmpty() }
                    ?.let { params["spx"] = it }
            }
        }
        return params
    }

    private fun build(
        scheme: String,
        authority: String,
        params: Map<String, String>,
        tag: String,
    ): String {
        val query = params.entries.joinToString("&") { (key, value) ->
            "${percentEncode(key)}=${percentEncode(value)}"
        }
        val fragment = if (tag.isEmpty()) "" else "#${percentEncode(tag)}"
        val suffix = if (query.isEmpty()) "" else "?$query"
        return "$scheme://$authority$suffix$fragment"
    }

    private fun authority(host: String, port: Int): String {
        val displayHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "$displayHost:$port"
    }

    private fun JSONObject.firstObject(parent: String, name: String): JSONObject? =
        optJSONObject(parent)?.firstObject(name)

    private fun JSONObject.firstObject(name: String): JSONObject? {
        val array: JSONArray = optJSONArray(name) ?: return null
        if (array.length() == 0) return null
        return array.optJSONObject(0)
    }

    private fun JSONObject.stringList(name: String): List<String>? {
        val array = optJSONArray(name) ?: return null
        return List(array.length()) { index -> array.optString(index) }
            .filter { it.isNotEmpty() }
    }

    /** RFC 3986 percent-encoding; spaces become `%20`, never `+`. */
    internal fun percentEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
