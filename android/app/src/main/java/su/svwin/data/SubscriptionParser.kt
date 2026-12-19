package su.svwin.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A `subscription-loaded-v1` document could not be understood. */
class SubscriptionParseException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Parses the `subscription-loaded-v1` JSON returned by
 * `NativeCore.loadSubscription`/`parseSubscription` (`contracts/jni.md`).
 *
 * Pure JVM code so it is covered by local unit tests.
 */
object SubscriptionParser {

    /** Major version this build understands. */
    const val SUPPORTED_API_VERSION = 1

    /** @throws SubscriptionParseException when [json] is not a supported document. */
    fun parse(json: String): LoadedSubscription {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) throw SubscriptionParseException("empty subscription response")
        val root = try {
            JSONObject(trimmed)
        } catch (error: JSONException) {
            throw SubscriptionParseException("subscription response is not a JSON object", error)
        }

        val version = root.requireInt("api_version")
        if (version != SUPPORTED_API_VERSION) {
            throw SubscriptionParseException("unsupported api_version $version")
        }

        return LoadedSubscription(
            identity = root.optionalString("identity").orEmpty(),
            meta = parseMeta(root.optionalObject("meta")),
            warnings = parseWarnings(root.optionalArray("warnings")),
            outbounds = parseOutbounds(root.optionalArray("outbounds")),
        )
    }

    private fun parseMeta(meta: JSONObject?): SubscriptionMeta {
        if (meta == null) return SubscriptionMeta()
        return SubscriptionMeta(
            title = meta.optionalString("title"),
            updateIntervalHours = meta.optionalLong("update_interval_hours"),
            userinfo = parseUserinfo(meta.optionalObject("userinfo")),
            supportUrl = meta.optionalString("support_url"),
            webPageUrl = meta.optionalString("web_page_url"),
            fallbackUrl = meta.optionalString("fallback_url"),
            host = meta.optionalString("host"),
        )
    }

    private fun parseUserinfo(userinfo: JSONObject?): SubscriptionUserinfo? {
        if (userinfo == null) return null
        return SubscriptionUserinfo(
            upload = userinfo.optionalLong("upload"),
            download = userinfo.optionalLong("download"),
            total = userinfo.optionalLong("total"),
            expire = userinfo.optionalLong("expire"),
        )
    }

    private fun parseWarnings(warnings: JSONArray?): List<String> {
        if (warnings == null) return emptyList()
        return List(warnings.length()) { index ->
            try {
                warnings.getString(index)
            } catch (error: JSONException) {
                throw SubscriptionParseException("warnings[$index] is not a string", error)
            }
        }
    }

    private fun parseOutbounds(outbounds: JSONArray?): List<SubscriptionOutbound> {
        if (outbounds == null) return emptyList()
        return List(outbounds.length()) { index ->
            val entry = try {
                outbounds.getJSONObject(index)
            } catch (error: JSONException) {
                throw SubscriptionParseException("outbounds[$index] is not an object", error)
            }
            SubscriptionOutbound(
                tag = entry.optionalString("tag").orEmpty(),
                protocol = entry.optionalString("protocol")
                    ?: throw SubscriptionParseException("outbounds[$index].protocol is missing"),
                raw = entry.optionalObject("raw"),
                name = entry.optionalString("name")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

private fun JSONObject.requireInt(name: String): Int {
    if (!has(name) || isNull(name)) {
        throw SubscriptionParseException("$name is missing")
    }
    return try {
        getInt(name)
    } catch (error: JSONException) {
        throw SubscriptionParseException("$name is not an integer", error)
    }
}

private fun JSONObject.optionalString(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return try {
        getString(name)
    } catch (error: JSONException) {
        throw SubscriptionParseException("$name is not a string", error)
    }
}

private fun JSONObject.optionalLong(name: String): Long? {
    if (!has(name) || isNull(name)) return null
    return try {
        getLong(name)
    } catch (error: JSONException) {
        throw SubscriptionParseException("$name is not a number", error)
    }
}

private fun JSONObject.optionalObject(name: String): JSONObject? {
    if (!has(name) || isNull(name)) return null
    return try {
        getJSONObject(name)
    } catch (error: JSONException) {
        throw SubscriptionParseException("$name is not an object", error)
    }
}

private fun JSONObject.optionalArray(name: String): JSONArray? {
    if (!has(name) || isNull(name)) return null
    return try {
        getJSONArray(name)
    } catch (error: JSONException) {
        throw SubscriptionParseException("$name is not an array", error)
    }
}
