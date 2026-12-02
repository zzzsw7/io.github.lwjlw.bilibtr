package io.github.lwjlw.bilibtr.settings

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 界面 → 注入侧 的通道（**回环 TCP**，不是 ContentProvider）。
 *
 * ## 为什么不用 ContentProvider
 * Android 11+ 的**软件包可见性**会让 B站 进程报
 * `Unknown authority io.github.lwjlw.bilibtr.settings` ——
 * 除非 B站 自己的清单里声明 `<queries>`，而那是不可能的。
 *
 * 回环 TCP（`127.0.0.1`）没有任何这类限制，代理本身就是这么跑的。
 *
 * ## 端口探测（2026-12-02 修）
 * 注入侧是 **B站 的 5 个进程各绑一个端口**（`18889 + pid % 16`），
 * 因为固定单端口时只有一个进程能绑上，其余全 `EADDRINUSE`，
 * 于是界面很可能连到"没在播放的进程"，测速面板就永远是空/不更新。
 *
 * 所以这里每次先扫 `18889..18904`，用 `/pid` 读回每个端口的
 * `bytes` / `requests`，**挑流量最大的那个**（真正在播放的进程）。
 * 扫描结果缓存 [PORT_TTL_MS]，避免每秒都扫 16 个端口。
 *
 * ⚠️ **所有方法都必须在 IO 线程调用**（主线程发网络请求会抛
 * `NetworkOnMainThreadException`，被 runCatching 吞掉后就表现为"永远未连接"）。
 */
object ConfigClient {

    /** 与注入侧 [io.github.lwjlw.bilibtr.proxy.ConfigServer.PORT_BASE] 保持一致。 */
    private const val PORT_BASE = 18889

    /** 与注入侧 PORT_SPAN 保持一致。 */
    private const val PORT_SPAN = 16

    private const val TIMEOUT_MS = 1200

    /** 端口探测结果的缓存时长。播放中会切换进程（主进程 ↔ :ijkservice），所以别缓存太久。 */
    private const val PORT_TTL_MS = 3000L

    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "btr-cfg-client").apply { isDaemon = true }
    }

    private const val TAG = "BTR-UI"

    @Volatile
    private var cachedPort: Int = 0

    @Volatile
    private var cachedAt: Long = 0L

    private fun urlFor(port: Int, path: String) = "http://127.0.0.1:$port$path"

    private fun getOn(port: Int, path: String, timeout: Int): String = try {
        val c = (URL(urlFor(port, path)).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeout
            readTimeout = timeout
        }
        val text = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        text
    } catch (t: Throwable) {
        // 不要静默吞掉：之前就是因为吞了异常，界面一直"未连接"却查不出原因
        Log.w(TAG, "GET :$port$path 失败: $t")
        ""
    }

    private fun postOn(port: Int, path: String, body: String): Boolean = try {
        val c = (URL(urlFor(port, path)).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            doOutput = true
        }
        c.outputStream.use { it.write(body.toByteArray()) }
        val ok = c.responseCode in 200..299
        c.disconnect()
        ok
    } catch (t: Throwable) {
        Log.w(TAG, "POST :$port$path 失败: $t")
        false
    }

    /**
     * 找出**正在播放的那个进程**的端口。
     *
     * 判据：`/pid` 返回的 `bytes` 最大者；全为 0 时退化为"第一个能 ping 通的"。
     * 返回 0 表示注入侧完全不在线（B站 没跑）。
     */
    private fun pickPort(force: Boolean = false): Int {
        val now = System.currentTimeMillis()
        if (!force && cachedPort != 0 && now - cachedAt < PORT_TTL_MS) return cachedPort

        var best = 0
        var bestBytes = -1L
        var firstAlive = 0

        for (i in 0 until PORT_SPAN) {
            val p = PORT_BASE + i
            val text = getOn(p, "/pid", 200)
            if (text.isEmpty()) continue
            if (firstAlive == 0) firstAlive = p
            val bytes = text.lineSequence()
                .firstOrNull { it.startsWith("bytes=") }
                ?.removePrefix("bytes=")?.trim()?.toLongOrNull() ?: 0L
            if (bytes > bestBytes) {
                bestBytes = bytes
                best = p
            }
        }

        val chosen = if (best != 0) best else firstAlive
        cachedPort = chosen
        cachedAt = now
        if (chosen != 0) Log.i(TAG, "pickPort -> $chosen (bytes=$bestBytes)")
        return chosen
    }

    /** 所有已绑定端口的 (port, bytes)，用于诊断。 */
    fun alivePorts(): List<Pair<Int, Long>> {
        val out = ArrayList<Pair<Int, Long>>()
        for (i in 0 until PORT_SPAN) {
            val p = PORT_BASE + i
            val text = getOn(p, "/pid", 150)
            if (text.isEmpty()) continue
            val bytes = text.lineSequence()
                .firstOrNull { it.startsWith("bytes=") }
                ?.removePrefix("bytes=")?.trim()?.toLongOrNull() ?: 0L
            out.add(p to bytes)
        }
        return out
    }

    /** 带端口探测的 GET；指定端口失败时重扫一次。 */
    private fun get(path: String, timeout: Int = TIMEOUT_MS): String {
        var p = pickPort()
        if (p == 0) return ""
        var text = getOn(p, path, timeout)
        if (text.isEmpty()) {
            // 进程可能刚重启/换了端口，强制重扫一次
            p = pickPort(force = true)
            if (p == 0) return ""
            text = getOn(p, path, timeout)
        }
        return text
    }

    /**
     * 把设置推给注入侧。
     *
     * ⚠️ 设置必须**推给所有在线端口**：写入 `btr.conf` 是每个进程各自做的，
     * 只推给"在播放的那个"会导致其它进程仍用旧值（且下次覆写文件时会抹掉）。
     */
    fun push(s: BtrSettings, onResult: ((Boolean) -> Unit)? = null) {
        pool.execute {
            val body = buildString {
                appendLine("enabled=${s.enabled}")
                appendLine("mode=${s.mode}")
                appendLine("concurrency=${s.concurrency}")
                appendLine("minsplitkb=${s.minSplitKb}")
                appendLine("port=${s.port}")
                appendLine("bufsizekb=${s.bufferSizeKb}")
                appendLine("buftimems=${s.bufferTimeMs}")
                appendLine("ball=${s.ball}")
                appendLine("autopick=${s.autoPick}")
                appendLine("toast=${s.toast}")
                appendLine("p2p=${s.p2p}")
            }
            // 广播给所有在线进程
            var anyOk = false
            for (i in 0 until PORT_SPAN) {
                val p = PORT_BASE + i
                if (postOn(p, "/config", body)) anyOk = true
            }
            Log.i(TAG, "push ok=$anyOk body=${body.replace("\n", " ")}")
            onResult?.invoke(anyOk)
        }
    }

    /** 测速数据（JSON）；IO 线程调用。 */
    fun fetchStats(): String = get("/stats")

    /** 当前播放的流 + 全部候选测速结果（JSON）；IO 线程调用。 */
    fun fetchInfo(): String = get("/info")

    /**
     * 汇总**所有在线进程**的 `/info`，取信息最完整的那份。
     *
     * 为什么不能只问一个进程：候选池与 `stDone`/`stTotal` 都是**进程内**状态。
     * 界面如果连到的进程不是发起测速的那个，它的 `stTotal` 一直是 0。
     *
     * ⚠️ 打分规则（2026-12-02 第二版）：
     *   原先是「stTotal 大者优先 + 已完成加权」，但 `hosts` 数量用的是
     *   `json.count { it == '{' }` 这种粗略估计，`stTotal == 0` 的进程
     *   也可能因为别的原因得高分，导致界面拿到空的 info。
     *   现在改成明确的优先级：
     *     1. `stTotal > 0` 的一律优先于 `stTotal == 0`（后者说明没测过速）
     *     2. 候选节点（hosts 数组长度）多的优先
     *     3. `stTotal` 大的优先
     *     4. 已完成的优先
     */
    fun fetchInfoMerged(): String {
        var best = ""
        var bestKey = Long.MIN_VALUE
        for (i in 0 until PORT_SPAN) {
            val p = PORT_BASE + i
            val text = getOn(p, "/info", 300)
            if (text.isEmpty()) continue
            val total = intField(text, "stTotal")
            val done = intField(text, "stDone")
            val hosts = countHosts(text)
            // 分层编码：有测速进度 > 无进度；然后节点数；然后 total；最后完成标记
            var key = 0L
            if (total > 0) key += 1L shl 40
            key += (hosts.coerceAtMost(999L)) shl 28
            key += (total.coerceAtMost(9999)).toLong() shl 12
            if (total > 0 && done >= total) key += 1
            if (key > bestKey) {
                bestKey = key
                best = text
            }
        }
        return best
    }

    /** 数 hosts 数组里的元素个数（比数 `{` 可靠）。 */
    private fun countHosts(json: String): Long {
        val start = json.indexOf("\"hosts\":[")
        if (start < 0) return 0L
        var i = start + "\"hosts\":[".length
        var depth = 1
        var n = 0L
        var inStr = false
        var esc = false
        while (i < json.length) {
            val c = json[i]
            if (esc) { esc = false; i++; continue }
            if (c == '\\') { esc = true; i++; continue }
            if (c == '"') { inStr = !inStr; i++; continue }
            if (!inStr) {
                when (c) {
                    '[' -> depth++
                    ']' -> { depth--; if (depth == 0) return n }
                    '{' -> if (depth == 1) n++
                }
            }
            i++
        }
        return n
    }

    private fun intField(json: String, name: String): Int {
        val m = Regex("\"$name\"\\s*:\\s*(-?\\d+)").find(json) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    /**
     * 让注入侧对全部候选节点测速。
     *
     * ⚠️ 必须发给**所有在线端口**：候选池是按进程维护的，
     * 只发给一个进程的话，界面轮询 `/info` 的 `stDone` 永远到不了 `stTotal`，
     * 按钮就卡在"测速中 0/N"（这就是之前的现象）。
     */
    fun speedTest(): Boolean {
        var any = false
        for (i in 0 until PORT_SPAN) {
            val p = PORT_BASE + i
            if (getOn(p, "/speedtest", 3000).isNotEmpty()) any = true
        }
        return any
    }

    /** 手动锁定某个节点（host 传空 = 恢复自动）；IO 线程调用。 */
    fun pin(host: String): Boolean {
        val q = java.net.URLEncoder.encode(host, "UTF-8")
        var any = false
        for (i in 0 until PORT_SPAN) {
            val p = PORT_BASE + i
            if (getOn(p, "/pin?h=$q", TIMEOUT_MS).isNotEmpty()) any = true
        }
        return any
    }

    /** 开关"自动切换最快节点"；IO 线程调用。 */
    fun setAuto(on: Boolean): Boolean {
        val v = if (on) "1" else "0"
        var any = false
        for (i in 0 until PORT_SPAN) {
            val p = PORT_BASE + i
            if (getOn(p, "/auto?on=$v", TIMEOUT_MS).isNotEmpty()) any = true
        }
        return any
    }

    /** 注入侧是否在线（B站 是否在跑）；IO 线程调用。 */
    fun ping(): Boolean = pickPort(force = true) != 0
}
