package su.svwin.data

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLinkBuilderTest {

    private val vlessJson = JSONObject(
        """
        {
          "tag": "🇩🇪 DE | Node",
          "protocol": "vless",
          "settings": {"vnext": [{"address": "203.0.113.10", "port": 443,
            "users": [{"id": "11111111-1111-4111-8111-111111111111",
                       "flow": "xtls-rprx-vision", "encryption": "none"}]}]},
          "streamSettings": {
            "network": "ws",
            "security": "tls",
            "tlsSettings": {"serverName": "cdn.example.com",
                            "alpn": ["h2", "http/1.1"], "fingerprint": "chrome"},
            "wsSettings": {"path": "/ws?ed=2048", "headers": {"Host": "cdn.example.com"}}
          }
        }
        """.trimIndent(),
    )

    @Test
    fun vlessLinkCarriesTransportAndTls() {
        val link = ShareLinkBuilder.fromOutbound(vlessJson)!!

        assertTrue(link.startsWith("vless://11111111-1111-4111-8111-111111111111@203.0.113.10:443?"))
        assertTrue(link.contains("type=ws"))
        assertTrue(link.contains("security=tls"))
        assertTrue(link.contains("sni=cdn.example.com"))
        assertTrue(link.contains("fp=chrome"))
        assertTrue(link.contains("flow=xtls-rprx-vision"))
        assertTrue(link.contains("encryption=none"))
        assertTrue(link.contains("path=%2Fws%3Fed%3D2048"))
        assertTrue(link.contains("host=cdn.example.com"))
        assertTrue(link.contains("alpn=h2%2Chttp%2F1.1"))
        assertTrue(link.endsWith("#%F0%9F%87%A9%F0%9F%87%AA%20DE%20%7C%20Node"))
    }

    @Test
    fun vlessRealityLinkCarriesRealityKeys() {
        val json = JSONObject(
            """
            {
              "tag": "R",
              "protocol": "vless",
              "settings": {"vnext": [{"address": "r.example", "port": 443,
                "users": [{"id": "11111111-1111-4111-8111-111111111111"}]}]},
              "streamSettings": {"network": "tcp", "security": "reality",
                "realitySettings": {"serverName": "www.example.com",
                                    "publicKey": "PUB", "shortId": "0123abcd",
                                    "fingerprint": "chrome", "spiderX": "/"}}
            }
            """.trimIndent(),
        )

        val link = ShareLinkBuilder.fromOutbound(json)!!

        assertTrue(link.contains("security=reality"))
        assertTrue(link.contains("pbk=PUB"))
        assertTrue(link.contains("sid=0123abcd"))
        assertTrue(link.contains("sni=www.example.com"))
        assertTrue(link.contains("spx=%2F"))
    }

    @Test
    fun trojanLinkIsBuilt() {
        val json = JSONObject(
            """
            {
              "tag": "TJ",
              "protocol": "trojan",
              "settings": {"servers": [{"address": "t.example", "port": 8443,
                "password": "p@ss word"}]},
              "streamSettings": {"network": "tcp", "security": "tls",
                "tlsSettings": {"serverName": "t.example"}}
            }
            """.trimIndent(),
        )

        val link = ShareLinkBuilder.fromOutbound(json)!!

        assertTrue(link.startsWith("trojan://p%40ss%20word@t.example:8443?"))
        assertTrue(link.contains("security=tls"))
        assertTrue(link.contains("sni=t.example"))
        assertTrue(link.endsWith("#TJ"))
    }

    @Test
    fun shadowsocksLinkIsSip002() {
        val json = JSONObject(
            """
            {
              "tag": "SS",
              "protocol": "shadowsocks",
              "settings": {"servers": [{"address": "s.example", "port": 8388,
                "method": "aes-256-gcm", "password": "p@ss"}]}
            }
            """.trimIndent(),
        )

        val link = ShareLinkBuilder.fromOutbound(json)!!

        assertTrue(link.startsWith("ss://"))
        assertTrue(link.endsWith("@s.example:8388#SS"))
        val userInfo = link.removePrefix("ss://").substringBefore('@')
        val decoded = String(Base64.getUrlDecoder().decode(userInfo.padEnd((userInfo.length + 3) / 4 * 4, '=')))
        assertEquals("aes-256-gcm:p@ss", decoded)
    }

    @Test
    fun vmessLinkIsBase64Json() {
        val json = JSONObject(
            """
            {
              "tag": "VM",
              "protocol": "vmess",
              "settings": {"vnext": [{"address": "v.example", "port": 443,
                "users": [{"id": "44444444-4444-4444-8444-444444444444",
                           "alterId": 0, "security": "auto"}]}]},
              "streamSettings": {"network": "ws", "security": "tls",
                "tlsSettings": {"serverName": "v.example"},
                "wsSettings": {"path": "/vm", "headers": {"Host": "cdn.example"}}}
            }
            """.trimIndent(),
        )

        val link = ShareLinkBuilder.fromOutbound(json)!!

        assertTrue(link.startsWith("vmess://"))
        val decoded = String(Base64.getDecoder().decode(link.removePrefix("vmess://")))
        val payload = JSONObject(decoded)
        assertEquals("v.example", payload.getString("add"))
        assertEquals("443", payload.getString("port"))
        assertEquals("44444444-4444-4444-8444-444444444444", payload.getString("id"))
        assertEquals("VM", payload.getString("ps"))
        assertEquals("ws", payload.getString("net"))
        assertEquals("tls", payload.getString("tls"))
        assertEquals("v.example", payload.getString("sni"))
        assertEquals("/vm", payload.getString("path"))
        assertEquals("cdn.example", payload.getString("host"))
    }

    @Test
    fun unsupportedProtocolHasNoLink() {
        val json = JSONObject(
            """{"tag": "WG", "protocol": "wireguard",
               "settings": {"secretKey": "x", "peers": []}}""",
        )

        assertNull(ShareLinkBuilder.fromOutbound(json))
        assertNull(ShareLinkBuilder.fromOutbound(null))
    }

    @Test
    fun generatedVlessLinkIsRecognizedForImport() {
        val link = ShareLinkBuilder.fromOutbound(vlessJson)!!

        val payload = ImportPayload.parse(link)

        assertEquals(ImportPayload.ShareLinks(listOf(link)), payload)
    }

    @Test
    fun generatedVmessAndSsLinksAreRecognizedForImport() {
        val vmess = JSONObject(
            """{"tag": "VM", "protocol": "vmess",
               "settings": {"vnext": [{"address": "v.example", "port": 443,
                 "users": [{"id": "44444444-4444-4444-8444-444444444444"}]}]}}""",
        )
        val ss = JSONObject(
            """{"tag": "SS", "protocol": "shadowsocks",
               "settings": {"servers": [{"address": "s.example", "port": 8388,
                 "method": "aes-256-gcm", "password": "secret"}]}}""",
        )

        for (raw in listOf(vmess, ss)) {
            val link = ShareLinkBuilder.fromOutbound(raw)!!
            assertTrue(link, ImportPayload.parse(link) is ImportPayload.ShareLinks)
        }
    }

    @Test
    fun ipv6HostIsBracketed() {
        val json = JSONObject(
            """{"tag": "V6", "protocol": "vless",
               "settings": {"vnext": [{"address": "2001:db8::1", "port": 443,
                 "users": [{"id": "11111111-1111-4111-8111-111111111111"}]}]}}""",
        )

        assertTrue(ShareLinkBuilder.fromOutbound(json)!!.startsWith("vless://11111111-1111-4111-8111-111111111111@[2001:db8::1]:443"))
    }
}
