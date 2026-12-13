package io.github.kirinbunny.bilisponsorskip

import java.util.concurrent.ConcurrentHashMap

/** 接入点策略：自动在多节点间择优，或固定使用用户填写的地址。 */
internal enum class ServerMode(val persistedValue: String) {
    AUTO("auto"),
    MANUAL("manual");

    companion object {
        fun fromPersisted(value: String?, default: ServerMode = AUTO): ServerMode =
            entries.firstOrNull { it.persistedValue == value } ?: default
    }
}

internal data class NodeStatus(
    val node: ServerNode,
    val latencyMs: Long?,
    val failureStreak: Int,
    val blockedUntil: Long,
) {
    fun isBlocked(now: Long): Boolean = blockedUntil > now
}

/**
 * 节点池：决定「这一次请求打哪个地址」。
 *
 * 三条规则：
 * 1. 自动模式只接管内置清单里的地址；用户填了清单外的自建服务器时，池退化成单节点，绝不劫持。
 * 2. 读可以走任何节点（数据同源）；写只走 read-write / upstream-first，且镜像需显式授权。
 * 3. 失败按节点退避，冷却中的节点排到最后但仍保留，避免全挂时彻底无节点可用。
 */
internal class ServerPool(
    private val catalog: () -> List<ServerNode>,
    private val configuredUrl: () -> String,
    private val mode: () -> ServerMode,
    private val allowMirrorWrite: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Health(
        var latencyMs: Long = UNKNOWN_LATENCY_MS,
        var failureStreak: Int = 0,
        var blockedUntil: Long = 0L,
    )

    private val health = ConcurrentHashMap<String, Health>()

    fun markSuccess(url: String, latencyMs: Long) {
        val entry = health.getOrPut(url) { Health() }
        entry.failureStreak = 0
        entry.blockedUntil = 0L
        entry.latencyMs = if (latencyMs <= 0) {
            UNKNOWN_LATENCY_MS
        } else if (entry.latencyMs <= 0) {
            latencyMs
        } else {
            (entry.latencyMs * 3 + latencyMs) / 4
        }
    }

    fun markFailure(url: String, retryable: Boolean) {
        val entry = health.getOrPut(url) { Health() }
        entry.failureStreak += 1
        entry.blockedUntil = clock() + if (retryable) backoffMs(entry.failureStreak) else SHORT_BLOCK_MS
    }

    /** 供 UI 展示：按当前健康度排序后的节点列表。 */
    fun statuses(): List<NodeStatus> = ordered(baseNodes()).map { node ->
        val entry = health[node.url]
        NodeStatus(
            node = node,
            latencyMs = entry?.latencyMs?.takeIf { it > 0 },
            failureStreak = entry?.failureStreak ?: 0,
            blockedUntil = entry?.blockedUntil ?: 0L,
        )
    }

    /** 当前最适合读取的地址；池为空时回落到用户配置。 */
    fun readUrl(): String = nextUrl(writable = false, exclude = emptySet()) ?: resolvedConfigured()

    /** 写入地址：不接受写入的节点不参与；若全不可用则回落到用户配置，保持旧行为。 */
    fun writeUrl(): String = nextUrl(writable = true, exclude = emptySet()) ?: resolvedConfigured()

    /**
     * 取下一个候选地址。exclude 用于同一次请求内的故障转移，避免反复打同一个死地址。
     * 已冷却的节点排在最后而不是直接剔除，保证「全挂」时仍有一次尝试机会。
     */
    fun nextUrl(writable: Boolean, exclude: Set<String>): String? {
        val candidates = ordered(baseNodes())
            .filter { node -> if (writable) acceptsWrites(node) else true }
            .filter { node -> node.url !in exclude }
            .ifEmpty { return null }
        return candidates.first().url
    }

    private fun acceptsWrites(node: ServerNode): Boolean =
        node.writeMode.acceptsWrites && (node.role == NodeRole.PRIMARY || allowMirrorWrite())

    private fun resolvedConfigured(): String =
        ServerConnection.resolve(configuredUrl())

    /**
     * 候选池：自动模式下是「配置地址置顶 + 清单其余节点」；
     * 手动模式或配置了清单外地址时只有配置地址本身。
     */
    private fun baseNodes(): List<ServerNode> {
        val configured = ServerConnection.normalize(configuredUrl())
        val catalogNodes = catalog()
        if (mode() != ServerMode.AUTO || catalogNodes.isEmpty()) {
            return listOf(syntheticNode(configured, catalogNodes))
        }
        val known = catalogNodes.firstOrNull { it.url == configured }
            ?: return listOf(syntheticNode(configured, catalogNodes))
        return listOf(known) + catalogNodes.filter { it.url != known.url }
    }

    /** 清单外的自建地址按「主站 + 可读写」处理，用户自己的服务器本就允许写入。 */
    private fun syntheticNode(configured: String?, catalogNodes: List<ServerNode>): ServerNode {
        val url = configured ?: ServerConnection.DEFAULT_URL
        return catalogNodes.firstOrNull { it.url == url } ?: ServerNode(
            url = url,
            role = NodeRole.PRIMARY,
            writeMode = NodeWriteMode.READ_WRITE,
            ipStack = NodeIpStack.UNKNOWN,
            region = "",
            providerName = "",
            upstreamUrl = "",
        )
    }

    private fun ordered(nodes: List<ServerNode>): List<ServerNode> {
        val now = clock()
        return nodes.sortedWith(
            compareBy<ServerNode> { node -> if (isBlocked(node.url, now)) 1 else 0 }
                .thenBy { node -> if (node.ipStack.ipv6Only) 1 else 0 }
                .thenBy { node -> effectiveLatency(node.url) }
                .thenBy { node -> health[node.url]?.failureStreak ?: 0 }
                .thenBy { node -> if (node.role == NodeRole.PRIMARY) 0 else 1 },
        )
    }

    private fun isBlocked(url: String, now: Long): Boolean =
        (health[url]?.blockedUntil ?: 0L) > now

    private fun effectiveLatency(url: String): Long =
        health[url]?.latencyMs?.takeIf { it > 0 } ?: UNKNOWN_LATENCY_MS

    private fun backoffMs(streak: Int): Long = when {
        streak <= 1 -> FIRST_BACKOFF_MS
        streak == 2 -> SECOND_BACKOFF_MS
        else -> MAX_BACKOFF_MS
    }

    companion object {
        const val UNKNOWN_LATENCY_MS = 1_500L
        const val FIRST_BACKOFF_MS = 30_000L
        const val SECOND_BACKOFF_MS = 2 * 60_000L
        const val MAX_BACKOFF_MS = 10 * 60_000L
        const val SHORT_BLOCK_MS = 30_000L
    }
}
