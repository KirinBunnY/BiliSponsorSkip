package io.github.kirinbunny.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerCatalogTest {
    private fun body(schemaVersion: Int = 4, servers: String) = """
        {"${'$'}schema":"x","schemaVersion":$schemaVersion,"updatedAt":"2026-12-12","servers":[$servers]}
    """.trimIndent()

    private val fullNode = """
        {
          "owner": "BilibiliSponsorBlock",
          "url": "https://bsb.prts.cc",
          "upstreamUrl": "",
          "role": "primary",
          "region": "SG",
          "mode": "read-write",
          "ipStack": "IPv4",
          "provider": {"name": "Re:BilibiliSponsorBlock", "url": "https://t.me/ReBiliSponsorBlock"}
        }
    """.trimIndent()

    @Test
    fun parsesSchemeV4Nodes() {
        val nodes = ServerCatalogParser.parse(body(servers = fullNode))!!.single()
        assertEquals("https://bsb.prts.cc", nodes.url)
        assertEquals(NodeRole.PRIMARY, nodes.role)
        assertEquals(NodeWriteMode.READ_WRITE, nodes.writeMode)
        assertEquals(NodeIpStack.IPV4, nodes.ipStack)
        assertEquals("SG", nodes.region)
        assertEquals("Re:BilibiliSponsorBlock", nodes.providerName)
    }

    @Test
    fun rejectsUnknownSchemaVersion() {
        assertNull(ServerCatalogParser.parse(body(schemaVersion = 5, servers = fullNode)))
        assertNull(ServerCatalogParser.parse(body(schemaVersion = 3, servers = fullNode)))
    }

    @Test
    fun rejectsBrokenDocuments() {
        assertNull(ServerCatalogParser.parse(""))
        assertNull(ServerCatalogParser.parse("not json"))
        assertNull(ServerCatalogParser.parse("""{"schemaVersion":4}"""))
    }

    @Test
    fun normalizesUrlsAndDropsUnusableEntries() {
        val nodes = ServerCatalogParser.parse(
            body(
                servers = """
                    {"url":"https://bsb.0doo.dev/","role":"mirror","mode":"upstream-first","provider":{"name":"","url":""}},
                    {"url":"https://bsb.0doo.dev","role":"mirror","mode":"read-only","provider":{"name":"","url":""}},
                    {"url":"http://insecure.example","role":"mirror","provider":{"name":"","url":""}},
                    {"url":"not a url","role":"mirror","provider":{"name":"","url":""}},
                    {"url":"https://bsb.nkbe.top","role":"mirror","mode":"","ipStack":"IPv6","provider":{"name":"NkBe","url":""}}
                """.trimIndent(),
            ),
        )!!
        assertEquals(listOf("https://bsb.0doo.dev", "https://bsb.nkbe.top"), nodes.map { it.url })
        // 同名地址保留第一次出现的那条，后面的模式不会被覆盖。
        assertEquals(NodeWriteMode.UPSTREAM_FIRST, nodes.first().writeMode)
        // 空 mode / 不认识的 ipStack 都退化成 unknown。
        assertEquals(NodeWriteMode.UNKNOWN, nodes.last().writeMode)
        assertTrue(nodes.last().ipStack.ipv6Only)
    }

    @Test
    fun treatsMissingRoleAsMirror() {
        val nodes = ServerCatalogParser.parse(
            body(servers = """{"url":"https://a.example","provider":{"name":"","url":""}}"""),
        )!!
        assertEquals(NodeRole.MIRROR, nodes.single().role)
        assertTrue(!nodes.single().writeMode.acceptsWrites)
    }
}
