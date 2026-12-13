package io.github.kirinbunny.bilisponsorskip

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

/** 节点类型，对应 server_list schema 的 role 字段。 */
internal enum class NodeRole(val persisted: String) {
    PRIMARY("primary"),
    MIRROR("mirror"),
}

/**
 * 节点读写模式，对应 server_list schema 的 mode 字段。
 * read-write：可读写；upstream-first：在线时把写入转发上游；read-only：仅读。
 * 空值按 unknown 处理，未知模式一律不参与写入。
 */
internal enum class NodeWriteMode(val persisted: String) {
    READ_WRITE("read-write"),
    UPSTREAM_FIRST("upstream-first"),
    READ_ONLY("read-only"),
    UNKNOWN("");

    val acceptsWrites: Boolean get() = this == READ_WRITE || this == UPSTREAM_FIRST
}

/** 节点支持的 IP 协议栈；仅 IPv6 的节点在没有 v6 的网络里必然超时，排序时降权。 */
internal enum class NodeIpStack(val persisted: String) {
    IPV4("IPv4"),
    IPV6("IPv6"),
    ALL("All"),
    UNKNOWN("");

    val ipv6Only: Boolean get() = this == IPV6
}

internal data class ServerNode(
    val url: String,
    val role: NodeRole,
    val writeMode: NodeWriteMode,
    val ipStack: NodeIpStack,
    val region: String,
    val providerName: String,
    val upstreamUrl: String,
)

/** 节点清单来源；SkipController 只依赖这个接口，便于测试注入。 */
internal fun interface ServerCatalog {
    fun nodes(): List<ServerNode>
}

/**
 * 解析并缓存 BilibiliSponsorBlock/server_list 的 servers.json（schemaVersion 4）。
 * 远程地址是单点，因此始终保留一份打包在 APK 里的清单作为兜底。
 */
internal class ServerCatalogRepository(
    context: Context,
    private val fetcher: (String) -> String? = ::fetchCatalog,
    private val clock: () -> Long = System::currentTimeMillis,
) : ServerCatalog {
    private val appContext = context.applicationContext
    private val preferences by lazy {
        appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    }
    private val refreshing = AtomicBoolean(false)

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedNodes: List<ServerNode> = emptyList()

    @Volatile
    var source: Source = Source.BUNDLED
        private set

    enum class Source { REMOTE, CACHE, BUNDLED }

    override fun nodes(): List<ServerNode> {
        if (!loaded) synchronized(this) {
            if (!loaded) {
                cachedNodes = readCached() ?: readBundled()
                source = when {
                    preferences.getString(KEY_JSON, null) != null && cachedNodes.isNotEmpty() -> Source.CACHE
                    else -> Source.BUNDLED
                }
                loaded = true
            }
        }
        return cachedNodes
    }

    /** 允许强制重新刷新（设置页「重新测速」或首次装载后调用）。 */
    fun refresh(force: Boolean = false) {
        if (!force && !isDue()) return
        if (!refreshing.compareAndSet(false, true)) return
        try {
            for (remote in REMOTE_SOURCES) {
                val body = fetcher(remote)
                if (body == null) {
                    Log.d("server catalog source unavailable: $remote")
                    continue
                }
                val parsed = ServerCatalogParser.parse(body) ?: continue
                if (parsed.isEmpty()) continue
                preferences.edit()
                    .putString(KEY_JSON, body)
                    .putLong(KEY_FETCHED_AT, clock())
                    .commit()
                cachedNodes = parsed
                loaded = true
                source = Source.REMOTE
                Log.d("server catalog refreshed from $remote: ${parsed.size} node(s)")
                return
            }
            Log.d("server catalog refresh failed; keeping ${nodes().size} node(s) from $source")
        } catch (error: Throwable) {
            Log.e("server catalog refresh failed", error)
        } finally {
            refreshing.set(false)
        }
    }

    private fun isDue(): Boolean {
        val fetchedAt = preferences.getLong(KEY_FETCHED_AT, 0L)
        return fetchedAt <= 0L || clock() - fetchedAt > TTL_MS
    }

    private fun readCached(): List<ServerNode>? {
        val body = preferences.getString(KEY_JSON, null) ?: return null
        return ServerCatalogParser.parse(body)?.takeIf { it.isNotEmpty() }
    }

    private fun readBundled(): List<ServerNode> =
        ServerCatalogParser.parse(BundledServerList.JSON).orEmpty()

    private companion object {
        const val PREFERENCES = "io_github_kirinbunny_bilisponsorskip_catalog"
        const val KEY_JSON = "catalog_json"
        const val KEY_FETCHED_AT = "catalog_fetched_at"
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_BODY_BYTES = 1 shl 19

        // GitHub raw 在国内经常不可达，jsDelivr 通常可用，第三个是节点维护者自己的镜像。
        val REMOTE_SOURCES = listOf(
            "https://cdn.jsdelivr.net/gh/BilibiliSponsorBlock/server_list@main/data/servers.json",
            "https://raw.githubusercontent.com/BilibiliSponsorBlock/server_list/main/data/servers.json",
            "https://nkbe.top/bilisponsorblock/servers.v4.json",
        )

        fun fetchCatalog(url: String): String? = runCatching {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 5_000
                connection.readTimeout = 8_000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "BiliSponsorSkip-server-catalog")
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (output.size() < MAX_BODY_BYTES) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.toString("UTF-8")
                }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }
}

/** 纯函数解析，便于单测覆盖坏数据与版本漂移。 */
internal object ServerCatalogParser {
    const val SUPPORTED_SCHEMA_VERSION = 4

    fun parse(body: String): List<ServerNode>? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        // 版本不认识就整体忽略，避免把 v5 的字段按 v4 语义误读。
        if (root.optInt("schemaVersion", -1) != SUPPORTED_SCHEMA_VERSION) return null
        val array = root.optJSONArray("servers") ?: return null

        val nodes = LinkedHashMap<String, ServerNode>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val url = ServerConnection.normalize(item.optString("url")) ?: continue
            if (!url.startsWith("https://")) continue
            val node = ServerNode(
                url = url,
                role = if (item.optString("role") == NodeRole.PRIMARY.persisted) NodeRole.PRIMARY else NodeRole.MIRROR,
                writeMode = NodeWriteMode.entries.firstOrNull { it.persisted == item.optString("mode") }
                    ?: NodeWriteMode.UNKNOWN,
                ipStack = NodeIpStack.entries.firstOrNull { it.persisted == item.optString("ipStack") }
                    ?: NodeIpStack.UNKNOWN,
                region = item.optString("region").take(32),
                providerName = item.optJSONObject("provider")?.optString("name").orEmpty().take(80),
                upstreamUrl = item.optString("upstreamUrl").take(200),
            )
            nodes.putIfAbsent(url, node)
        }
        return nodes.values.toList()
    }
}
