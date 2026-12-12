package com.dsh.app

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * dsh 运行时的单例持有者。
 *
 * 为什么要有它：以前每次 Activity 重建都会重启 node，退出再进来要等 20-40 秒。
 * 现在进程生命周期挂在应用上，Activity 只是"看"它：
 *   - 已经 Running：直接把 url 给 WebView，秒开
 *   - 正在 Starting：等它
 *   - 没起来：才真正启动
 */
object DshRuntime {

    private const val TAG = "DshRuntime"
    private const val PORT = 3080

    sealed class State {
        object Idle : State()
        object Starting : State()
        data class Running(val url: String) : State()
        data class Failed(val message: String) : State()
    }

    @Volatile
    var state: State = State.Idle
        private set

    @Volatile
    private var process: Process? = null
    @Volatile
    private var statusLine: String = ""

    private val pool = Executors.newSingleThreadExecutor()
    private val listeners = mutableListOf<(State) -> Unit>()

    /** 供界面显示"正在做什么"的细粒度状态 */
    val detail: String get() = statusLine

    fun addListener(l: (State) -> Unit) {
        synchronized(listeners) { listeners.add(l) }
        l(state)
    }

    fun removeListener(l: (State) -> Unit) {
        synchronized(listeners) { listeners.remove(l) }
    }

    private fun setState(s: State, detail: String = "") {
        state = s
        statusLine = detail
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { runCatching { it(s) } }
    }

    private fun setDetail(text: String) {
        statusLine = text
        Log.i(TAG, text)
    }

    fun isRunning(): Boolean = state is State.Running

    /** 已经在跑就直接返回 url，否则启动一个 */
    fun ensureStarted(ctx: Context, apiKey: String) {
        val current = state
        if (current is State.Running) return
        if (current is State.Starting) return

        setState(State.Starting, "启动 DSH…")
        pool.execute {
            try {
                prepare(ctx)
                val url = launch(ctx, apiKey)
                setState(State.Running(url), "已就绪")
            } catch (e: Throwable) {
                Log.e(TAG, "启动失败", e)
                setState(State.Failed(e.message ?: e.javaClass.simpleName), "启动失败")
            }
        }
    }

    /** 设置面板里"保存并重启"用 */
    fun restart(ctx: Context, apiKey: String) {
        stop()
        setState(State.Idle)
        ensureStarted(ctx, apiKey)
    }

    fun stop() {
        try {
            process?.destroy()
        } catch (_: Throwable) {
        }
        process = null
        setState(State.Idle, "已停止")
    }

    /* ---------------- 内部实现 ---------------- */

    private fun filesDirDsh(ctx: Context) = File(ctx.filesDir, "dsh")
    private fun dshRoot(ctx: Context) = File(filesDirDsh(ctx), "@deepseek-ai/dsh")

    private fun prepare(ctx: Context) {
        val cacert = File(ctx.filesDir, "cacert.pem")
        if (!cacert.exists()) {
            runCatching {
                ctx.assets.open("cacert.pem").use { input ->
                    cacert.outputStream().use { input.copyTo(it) }
                }
            }
        }

        val binJs = File(dshRoot(ctx), "lib/bin.js")
        if (binJs.exists()) {
            setDetail("运行环境已就绪")
            ensureWorkspace(ctx)
            return
        }

        setDetail("首次启动：解压运行环境（约 1 分钟）…")
        val root = filesDirDsh(ctx)
        root.deleteRecursively()
        root.mkdirs()

        ctx.assets.open("dsh-asset.tgz").use { input ->
            java.util.zip.GZIPInputStream(input).use { gz ->
                org.apache.commons.compress.archivers.tar.TarArchiveInputStream(gz).use { tar ->
                    var entry = tar.nextEntry
                    val rootCanonical = root.canonicalPath + File.separator
                    var count = 0
                    while (entry != null) {
                        val out = File(root, entry.name)
                        if (!out.canonicalPath.startsWith(rootCanonical)) {
                            throw SecurityException("非法路径：" + entry.name)
                        }
                        if (entry.isDirectory) out.mkdirs() else {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { tar.copyTo(it) }
                        }
                        count++
                        if (count % 2000 == 0) setDetail("解压中… $count 个文件")
                        entry = tar.nextEntry
                    }
                }
            }
        }
        setDetail("运行环境解压完成")
        ensureWorkspace(ctx)
    }

    private fun ensureWorkspace(ctx: Context) {
        val home = File(ctx.filesDir, "home").apply { mkdirs() }
        val work = File(ctx.filesDir, "work").apply { mkdirs() }
        val store = File(home, ".dsh/storages/workspace.json")
        if (store.exists()) return
        store.parentFile?.mkdirs()

        val id = java.util.UUID.randomUUID().toString()
        val canonical = try { work.canonicalPath } catch (_: Throwable) { work.absolutePath }
        val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", java.util.Locale.US)
            .format(java.util.Date())
        store.writeText("""
            {
              "unit": { "name": "workspace", "version": 2 },
              "global": {
                "initialized": true,
                "defaultWorkspaceId": "$id",
                "workspaceIds": ["$id"],
                "archivedSessionIds": [],
                "pinnedSessionIds": []
              },
              "tables": {
                "workspaces": {
                  "$id": {
                    "path": "$canonical",
                    "title": "work",
                    "sessionIds": [],
                    "createdAt": "$now",
                    "updatedAt": "$now"
                  }
                }
              }
            }
        """.trimIndent())
    }

    private fun launch(ctx: Context, apiKey: String): String {
        var lastError: IllegalStateException? = null
        for (port in PORT..PORT + 9) {
            try {
                return launchOnPort(ctx, apiKey, port)
            } catch (e: IllegalStateException) {
                if (!e.message.orEmpty().contains("EADDRINUSE")) throw e
                lastError = e
                setDetail("端口 $port 被占用，换下一个…")
            }
        }
        throw IllegalStateException("3080-3089 全被占用：" + (lastError?.message ?: ""))
    }

    private fun launchOnPort(ctx: Context, apiKey: String, port: Int): String {
        val node = File(ctx.applicationInfo.nativeLibraryDir, "libnode.so")
        if (!node.exists()) throw IllegalStateException("找不到 libnode.so")

        val binJs = File(dshRoot(ctx), "lib/bin.js")
        if (!binJs.exists()) throw IllegalStateException("缺少 lib/bin.js，资源包可能不完整")

        val home = File(ctx.filesDir, "home").apply { mkdirs() }
        val tmp = File(ctx.filesDir, "tmp").apply { mkdirs() }
        val logFile = File(ctx.filesDir, "dsh.log")
        logFile.writeText("")

        val pb = ProcessBuilder(
            node.absolutePath,
            "--expose-internals",
            binJs.absolutePath,
            "--profile", "web",
            "--no-open",
            "--port", port.toString()
        ).apply {
            directory(home)
            environment()["HOME"] = home.absolutePath
            environment()["TMPDIR"] = tmp.absolutePath
            environment()["PATH"] = "/system/bin:/system/xbin"
            environment()["LD_LIBRARY_PATH"] = ctx.applicationInfo.nativeLibraryDir
            environment()["LANG"] = "zh_CN.UTF-8"
            val cacert = File(ctx.filesDir, "cacert.pem")
            if (cacert.exists()) {
                environment()["NODE_EXTRA_CA_CERTS"] = cacert.absolutePath
                environment()["SSL_CERT_FILE"] = cacert.absolutePath
            }
            if (apiKey.isNotEmpty()) environment()["DEEPSEEK_API_KEY"] = apiKey
            redirectErrorStream(true)
            redirectOutput(logFile)
        }

        setDetail("启动 DSH…")
        val p = pb.start()
        process = p

        val urlPattern = Regex("""http://127\.0\.0\.1:$port/\?token=\S+""")
        val deadline = System.currentTimeMillis() + 180_000
        var lastReport = 0L

        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(400)
            val text = runCatching { logFile.readText() }.getOrDefault("")

            urlPattern.find(text)?.let { return it.value }

            if (!p.isAlive) {
                val tail = text.lines().filter { it.isNotBlank() }.takeLast(6).joinToString("\n")
                val marker = if (text.contains("EADDRINUSE")) "EADDRINUSE " else ""
                throw IllegalStateException("${marker}dsh 进程退出（exit=${p.exitValue()}）：\n$tail")
            }

            if (System.currentTimeMillis() - lastReport > 4000) {
                lastReport = System.currentTimeMillis()
                setDetail(if (text.isEmpty()) "启动中…（还没有输出）" else "启动中…（输出 ${text.length} 字）")
            }
        }
        throw IllegalStateException("dsh 3 分钟内没给出地址，看应用目录里的 dsh.log")
    }
}
