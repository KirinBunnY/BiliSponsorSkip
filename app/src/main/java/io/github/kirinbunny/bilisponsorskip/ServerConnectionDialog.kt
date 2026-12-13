package io.github.kirinbunny.bilisponsorskip

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ConcurrentLinkedQueue

/** 设置页与内嵌设置共用的一份接入策略。 */
internal data class ServerSelection(
    val mode: ServerMode,
    val url: String,
    val allowMirrorWrite: Boolean,
)

internal fun showServerConnectionDialog(
    activity: Activity,
    current: ServerSelection,
    catalog: () -> List<ServerNode>,
    onSave: (ServerSelection) -> Unit,
) {
    val density = activity.resources.displayMetrics.density
    fun dp(value: Int) = (value * density).toInt()

    val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }

    body.addView(TextView(activity).apply {
        text = "自动模式会从社区维护的节点清单里挑选可用且延迟最低的节点，" +
            "读取与写入分别路由；手动模式固定使用你填写的地址。"
    })

    val autoButton = RadioButton(activity).apply { text = "自动选择节点（推荐）" }
    val manualButton = RadioButton(activity).apply { text = "手动指定地址" }
    val modeGroup = RadioGroup(activity).apply {
        orientation = RadioGroup.VERTICAL
        addView(autoButton)
        addView(manualButton)
    }
    body.addView(modeGroup)

    val nodes = runCatching { catalog() }.getOrDefault(emptyList())
    val autoPanel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val sourceNote = TextView(activity).apply {
        text = if (nodes.isEmpty()) {
            "节点清单暂不可用，将回落到手动地址。"
        } else {
            "清单共 ${nodes.size} 个节点。模块运行时会自行探活并择优，这里的测速只用于人工对比。"
        }
    }
    autoPanel.addView(sourceNote)

    val nodeRows = linkedMapOf<String, TextView>()
    nodes.forEach { node ->
        val row = TextView(activity).apply {
            text = node.statusLine()
            setPadding(0, dp(3), 0, dp(3))
        }
        nodeRows[node.url] = row
        autoPanel.addView(row)
    }

    val probeButton = Button(activity).apply { text = "测试节点延迟" }
    if (nodes.isNotEmpty()) autoPanel.addView(probeButton)

    val manualPanel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = LinearLayout.GONE
    }
    val input = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        hint = "https://服务器 或 http://地址:端口"
        contentDescription = "服务器地址"
        setSingleLine(true)
        setText(ServerConnection.resolve(current.url))
    }
    val status = TextView(activity)
    ServerConnection.presets.forEach { (name, url) ->
        manualPanel.addView(Button(activity).apply {
            text = "$name\n$url"
            isAllCaps = false
            setOnClickListener { input.setText(url) }
        })
    }
    manualPanel.addView(input)
    manualPanel.addView(status)

    val test = Button(activity).apply { text = "测试连通性与延迟" }
    manualPanel.addView(test)

    body.addView(autoPanel)
    body.addView(manualPanel)

    val mirrorWrite = CheckBox(activity).apply {
        text = "允许把提交与投票发往镜像节点"
        isChecked = current.allowMirrorWrite
    }
    body.addView(mirrorWrite)
    body.addView(TextView(activity).apply {
        text = "关闭时写入只走主站。镜像节点是社区成员自建的反向代理，" +
            "开启后你的私有用户 ID 会经过对方服务器。"
    })

    fun applyMode() {
        val auto = autoButton.isChecked
        autoPanel.visibility = if (auto) LinearLayout.VISIBLE else LinearLayout.GONE
        manualPanel.visibility = if (auto) LinearLayout.GONE else LinearLayout.VISIBLE
    }
    if (current.mode == ServerMode.MANUAL || nodes.isEmpty()) {
        manualButton.isChecked = true
    } else {
        autoButton.isChecked = true
    }
    modeGroup.setOnCheckedChangeListener { _, _ -> applyMode() }
    applyMode()

    var revision = 0
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            revision++
            status.text = ""
        }

        override fun afterTextChanged(s: Editable?) = Unit
    })

    val dialog = AlertDialog.Builder(activity)
        .setTitle("服务器连接")
        .setView(ScrollView(activity).apply { addView(body) })
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)
        .setNeutralButton("恢复默认", null)
        .create()

    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            manualButton.isChecked = true
            applyMode()
            input.setText(ServerConnection.DEFAULT_URL)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (autoButton.isChecked) {
                onSave(ServerSelection(ServerMode.AUTO, ServerConnection.resolve(current.url), mirrorWrite.isChecked))
                dialog.dismiss()
                return@setOnClickListener
            }
            val raw = input.text.toString()
            if (ServerConnection.isRetiredPreset(raw)) {
                input.error = "该地址已停用，请改用清单中的节点"
                return@setOnClickListener
            }
            val normalized = ServerConnection.normalize(raw)
            if (normalized == null) {
                input.error = "请输入有效的 HTTP/HTTPS 根地址，不含账号、查询参数或片段"
            } else {
                onSave(ServerSelection(ServerMode.MANUAL, normalized, mirrorWrite.isChecked))
                dialog.dismiss()
            }
        }
    }

    test.setOnClickListener {
        val url = ServerConnection.normalize(input.text.toString())
        if (url == null) {
            input.error = "请输入有效的 HTTP/HTTPS 地址"
            return@setOnClickListener
        }
        val testedRevision = revision
        test.isEnabled = false
        status.text = "正在请求 API…"
        Thread({
            val result = ServerConnection.probe(url)
            activity.runOnUiThread {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                test.isEnabled = true
                if (revision == testedRevision) {
                    status.text = if (result.available) {
                        "可用 · ${result.elapsedMs} ms（完整 HTTP 请求）"
                    } else {
                        "不可用 · ${result.message.take(160)}（耗时 ${result.elapsedMs} ms）"
                    }
                }
            }
        }, "BiliSponsorSkip-server-test").apply { isDaemon = true }.start()
    }

    probeButton.setOnClickListener {
        probeButton.isEnabled = false
        sourceNote.text = "正在测试 ${nodes.size} 个节点…"
        val byUrl = nodes.associateBy { it.url }
        val pending = ConcurrentLinkedQueue(nodes.map { it.url })
        val workers = (1..minOf(PROBE_CONCURRENCY, nodes.size)).map { index ->
            Thread({
                while (true) {
                    val url = pending.poll() ?: break
                    val result = ServerConnection.probeReady(url)
                    val node = byUrl[url] ?: continue
                    val line = node.statusLine(
                        latencyMs = if (result.available) result.elapsedMs else null,
                        unavailableReason = if (result.available) null else result.message,
                    )
                    activity.runOnUiThread {
                        if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        nodeRows[url]?.text = line
                    }
                }
            }, "BiliSponsorSkip-server-probe-$index").apply { isDaemon = true; start() }
        }
        Thread({
            workers.forEach { it.join() }
            activity.runOnUiThread {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                probeButton.isEnabled = true
                sourceNote.text = "共 ${nodes.size} 个节点。延迟为 /api/ready 探活请求耗时，仅用于人工对比。"
            }
        }, "BiliSponsorSkip-server-probe-wait").apply { isDaemon = true }.start()
    }

    dialog.show()
}

private fun ServerNode.statusLine(latencyMs: Long? = null, unavailableReason: String? = null): String {
    val roleLabel = if (role == NodeRole.PRIMARY) "主站" else "镜像"
    val modeLabel = when (writeMode) {
        NodeWriteMode.READ_WRITE -> "可读写"
        NodeWriteMode.UPSTREAM_FIRST -> "上游优先"
        NodeWriteMode.READ_ONLY -> "仅读"
        NodeWriteMode.UNKNOWN -> "模式未知"
    }
    val marks = buildList {
        add(roleLabel)
        add(modeLabel)
        if (region.isNotBlank()) add(region)
        if (ipStack.ipv6Only) add("仅 IPv6")
    }.joinToString(" · ")
    val tail = when {
        unavailableReason != null -> " · 不可用（${unavailableReason.take(32)}）"
        latencyMs != null -> " ·  ${latencyMs}ms"
        else -> " · 未测试"
    }
    return "$url\n$marks$tail"
}

private const val PROBE_CONCURRENCY = 4
