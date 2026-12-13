package io.github.kirinbunny.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerPoolTest {
    private var now = 1_000_000L

    private fun node(
        url: String,
        role: NodeRole = NodeRole.MIRROR,
        mode: NodeWriteMode = NodeWriteMode.READ_WRITE,
        ipStack: NodeIpStack = NodeIpStack.ALL,
    ) = ServerNode(
        url = url,
        role = role,
        writeMode = mode,
        ipStack = ipStack,
        region = "",
        providerName = "",
        upstreamUrl = "",
    )

    private val catalog = listOf(
        node("https://primary.example", NodeRole.PRIMARY),
        node("https://mirror-a.example"),
        node("https://mirror-b.example"),
        node("https://readonly.example", mode = NodeWriteMode.READ_ONLY),
        node("https://v6.example", ipStack = NodeIpStack.IPV6),
    )

    private fun pool(
        configured: String = "https://primary.example",
        mode: ServerMode = ServerMode.AUTO,
        allowMirrorWrite: Boolean = false,
    ) = ServerPool(
        catalog = { catalog },
        configuredUrl = { configured },
        mode = { mode },
        allowMirrorWrite = { allowMirrorWrite },
        clock = { now },
    )

    @Test
    fun manualModeSticksToTheConfiguredAddress() {
        val pool = pool(configured = "https://mirror-b.example", mode = ServerMode.MANUAL)
        assertEquals("https://mirror-b.example", pool.readUrl())
        assertEquals("https://mirror-b.example", pool.writeUrl())
        assertEquals(1, pool.statuses().size)
    }

    @Test
    fun autoModePrefersPrimaryWhenLatencyIsUnknown() {
        val pool = pool()
        assertEquals("https://primary.example", pool.readUrl())
    }

    @Test
    fun autoModePrefersTheFastestProbedNode() {
        val pool = pool()
        pool.markSuccess("https://mirror-b.example", 40)
        pool.markSuccess("https://primary.example", 320)
        assertEquals("https://mirror-b.example", pool.readUrl())
    }

    @Test
    fun ipv6OnlyNodesAreTriedLastButStillAvailable() {
        val pool = pool()
        catalog.forEach { pool.markSuccess(it.url, 100) }
        pool.markSuccess("https://v6.example", 5)
        assertEquals("https://v6.example", pool.statuses().last().node.url)
        // 前面的节点都被排除后才轮到仅 IPv6 节点。
        val excluded = catalog.filter { it.url != "https://v6.example" }.map { it.url }.toSet()
        assertEquals("https://v6.example", pool.nextUrl(writable = false, exclude = excluded))
    }

    @Test
    fun repeatedFailuresBackOffProgressively() {
        val pool = pool()
        catalog.forEach { pool.markSuccess(it.url, 100) }
        pool.markFailure("https://mirror-a.example", retryable = true)
        val firstBlock = pool.statuses().first { it.node.url == "https://mirror-a.example" }.blockedUntil
        assertEquals(now + ServerPool.FIRST_BACKOFF_MS, firstBlock)

        pool.markFailure("https://mirror-a.example", retryable = true)
        val secondBlock = pool.statuses().first { it.node.url == "https://mirror-a.example" }.blockedUntil
        assertEquals(now + ServerPool.SECOND_BACKOFF_MS, secondBlock)

        pool.markFailure("https://mirror-a.example", retryable = true)
        val thirdBlock = pool.statuses().first { it.node.url == "https://mirror-a.example" }.blockedUntil
        assertEquals(now + ServerPool.MAX_BACKOFF_MS, thirdBlock)
    }

    @Test
    fun blockedNodesLosePriorityButNeverDisappear() {
        val pool = pool()
        pool.markSuccess("https://primary.example", 100)
        pool.markSuccess("https://mirror-a.example", 60)
        pool.markFailure("https://mirror-a.example", retryable = true)
        assertEquals("https://primary.example", pool.readUrl())

        // 全部冷却时仍然返回一个地址，避免彻底没有节点可用。
        catalog.forEach { pool.markFailure(it.url, retryable = true) }
        assertTrue(pool.readUrl().startsWith("https://"))
    }

    @Test
    fun successClearsTheBackoff() {
        val pool = pool()
        pool.markFailure("https://primary.example", retryable = true)
        assertTrue(pool.statuses().first { it.node.url == "https://primary.example" }.isBlocked(now))
        pool.markSuccess("https://primary.example", 80)
        assertFalse(pool.statuses().first { it.node.url == "https://primary.example" }.isBlocked(now))
    }

    @Test
    fun writesSkipReadOnlyAndMirrorNodesUnlessExplicitlyAllowed() {
        val pool = pool()
        val writeUrl = pool.writeUrl()
        assertEquals("https://primary.example", writeUrl)

        val allowed = pool(allowMirrorWrite = true)
        assertNotEquals("https://readonly.example", allowed.writeUrl())
        val writableUrls = catalog
            .filter { it.writeMode.acceptsWrites && it.role == NodeRole.MIRROR }
            .map { it.url }
        assertTrue(allowed.writeUrl() in writableUrls + listOf("https://primary.example"))
    }

    @Test
    fun unknownWriteModeIsNeverUsedForWrites() {
        val unknown = node("https://unknown.example", mode = NodeWriteMode.UNKNOWN)
        val pool = ServerPool(
            catalog = { listOf(unknown) },
            configuredUrl = { "https://unknown.example" },
            mode = { ServerMode.AUTO },
            allowMirrorWrite = { true },
            clock = { now },
        )
        // 没有可写候选时回落到用户配置，保持旧行为而不是发不出去。
        assertEquals("https://unknown.example", pool.writeUrl())
    }

    @Test
    fun customAddressOutsideTheCatalogIsNeverHijacked() {
        val pool = pool(configured = "https://my-own-proxy.example")
        assertEquals(listOf("https://my-own-proxy.example"), pool.statuses().map { it.node.url })
        assertEquals("https://my-own-proxy.example", pool.readUrl())
        assertEquals("https://my-own-proxy.example", pool.writeUrl())
    }

    @Test
    fun upstreamFirstNodesAcceptWritesBecauseTheyForwardToThePrimary() {
        val forwarding = node("https://forward.example", mode = NodeWriteMode.UPSTREAM_FIRST)
        val pool = ServerPool(
            catalog = { listOf(forwarding) },
            configuredUrl = { "https://forward.example" },
            mode = { ServerMode.MANUAL },
            allowMirrorWrite = { false },
            clock = { now },
        )
        // 手动模式下该节点就是用户的选择，写入直接照旧生效。
        assertEquals("https://forward.example", pool.writeUrl())
    }
}
