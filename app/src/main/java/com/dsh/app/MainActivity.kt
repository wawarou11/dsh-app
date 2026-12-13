package com.dsh.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.app.DownloadManager
import android.net.Uri
import android.os.Environment
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * DSH 安卓版。
 *
 * 三块界面：
 *   ① 启动页：只在 dsh 没起来时显示（首次解压 / 进程被杀后重启）
 *   ② 主界面：全屏 WebView，就是 DSH 自己的界面，外壳零装饰
 *   ③ 设置：右上角小齿轮，管 API key（可存多个）、重启、看路径
 *
 * dsh 进程由 [DshRuntime] 单例持有，所以退出再进来是秒开，不会重新启动。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "dsh"
    }

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var splash: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar

    private val ui = Handler(Looper.getMainLooper())
    private var loadedUrl: String? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val FILE_CHOOSER_REQ = 1001

    private val stateListener: (DshRuntime.State) -> Unit = { st -> ui.post { render(st) } }

    /* ---------------- 生命周期 ---------------- */

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        // 首次启动先看免责声明，不同意就退出
        if (!prefs().getBoolean("accepted_disclaimer", false)) {
            showDisclaimer()
            return
        }
        continueStartup()
    }

    private fun continueStartup() {
        // 前台服务保活（进程活着 dsh 就不会被回收）
        runCatching { startForegroundService(Intent(this, RuntimeService::class.java)) }

        val keys = loadKeys()
        if (keys.isEmpty()) {
            render(DshRuntime.State.Idle)
            showSettings(firstRun = true)
        } else {
            DshRuntime.ensureStarted(this, keys[activeIndex(keys)].key)
        }
        DshRuntime.addListener(stateListener)
    }

    /** 免责声明：说清楚这是什么、风险在哪、key 存哪 */
    private fun showDisclaimer(requireAccept: Boolean = true) {
        val body = """
            这是一个个人自制的第三方封装，不是 DeepSeek 官方发布的 App。

            · 内置的 DeepSeek Harness（DSH）代码版权归 DeepSeek，按其开源许可证使用；
              本封装只做了让它能在 Android 上运行的必要改动。
            · 模型能力来自你填写的 API key，费用由你的账号承担。key 只保存在本机，
              不会上传到任何第三方服务器。
            · AI 会犯错：它可能改错文件、执行错误命令、给出不准确的结论。
              重要文件请先备份，关键操作请自己核对。
            · 手机上的运行环境由 Termux 的 Node 运行时裁剪而来，不同机型/系统版本
              可能存在兼容问题，出问题不代表官方 DSH 有问题。
            · 本软件按"现状"提供，不附带任何担保；使用造成的数据损失或费用由使用者自负。

            【关于"完全访问"】
            DSH 原本有多种权限沙箱，但它们在 Android 上不可用。因此：
            · 要让 AI 执行命令（跑脚本、调用 bash），必须在 DSH 的权限模式里切到"完全访问"；
            · 那意味着这些命令以本 App 的身份运行——能读写本 App 的私有目录、
              以及你授权给本 App 的存储位置，DSH 侧不再有沙箱拦着；
            · 默认的沙箱模式会直接拒绝执行命令，此时只能用文件读写类工具。

            是否切换由你决定。不确定要跑的命令做了什么，就别切。
        """.trimIndent()

        val box = ScrollView(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = body
                textSize = 13f
                setLineSpacing(dp(4).toFloat(), 1f)
                setTextColor(Color.parseColor("#334155"))
            })
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("免责声明")
            .setView(box)
            .setCancelable(!requireAccept)

        if (requireAccept) {
            builder.setPositiveButton("同意并继续") { _, _ ->
                prefs().edit().putBoolean("accepted_disclaimer", true).apply()
                continueStartup()
            }.setNegativeButton("不同意，退出") { _, _ -> finishAffinity() }
        } else {
            builder.setPositiveButton("知道了", null)
        }
        builder.show()
    }

    override fun onDestroy() {
        DshRuntime.removeListener(stateListener)
        // 注意：这里【不】停止 dsh，让它在后台活着，下次进来秒开
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FILE_CHOOSER_REQ) {
            val cb = fileCallback
            fileCallback = null
            if (resultCode != RESULT_OK || data == null) {
                cb?.onReceiveValue(null)
                return
            }
            val uri = data.data
            val clip = data.clipData
            val uris: Array<Uri>? = when {
                clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                uri != null -> arrayOf(uri)
                else -> null
            }
            cb?.onReceiveValue(uris)
        }
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.visibility == View.VISIBLE && webView.canGoBack()) {
            webView.goBack()
        } else {
            moveTaskToBack(true)
        }
    }

    /* ---------------- 界面 ---------------- */

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }

        webView = WebView(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                // 关键：不启用宽视口，页面按设备宽度排版，
                // 元素更大、点得准（之前 useWideViewPort=true 导致整体缩小、按钮难点）
                useWideViewPort = false
                loadWithOverviewMode = false
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
                mediaPlaybackRequiresUserGesture = false
                // 硬件加速 + 提前布局，滚动和点击更跟手
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
            }
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            webChromeClient = object : WebChromeClient() {
                // <input type="file"> 点击时，WebView 默认什么都不做；
                // 不接这个回调，DSH 里的"上传/选文件"就是点了没反应。
                override fun onShowFileChooser(
                    view: WebView?,
                    callback: ValueCallback<Array<Uri>>?,
                    params: FileChooserParams?
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    return try {
                        val intent = params?.createIntent() ?: android.content.Intent(
                            android.content.Intent.ACTION_GET_CONTENT
                        ).apply {
                            addCategory(android.content.Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        startActivityForResult(intent, FILE_CHOOSER_REQ)
                        true
                    } catch (e: Throwable) {
                        fileCallback = null
                        false
                    }
                }
            }
            // 点链接/文件下载时，别让 WebView 自己吞掉
            setDownloadListener { url, _, _, mimetype, _ ->
                try {
                    if (url.startsWith("http")) {
                        val req = DownloadManager.Request(Uri.parse(url))
                        req.setMimeType(mimetype)
                        req.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        req.setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            Uri.parse(url).lastPathSegment ?: "download"
                        )
                        (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                        Toast.makeText(this@MainActivity, "开始下载", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "这个文件不能直接下载", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Throwable) {
                    Toast.makeText(this@MainActivity, "下载失败：" + e.message, Toast.LENGTH_SHORT).show()
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectStyle(view ?: return)
                }
            }
        }
        root.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        splash = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(64), dp(64), dp(64), dp(64))
        }
        splash.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(110), dp(110))
        })
        splash.addView(TextView(this).apply {
            text = "DeepSeek Harness"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(24), 0, dp(8))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        statusText = TextView(this).apply {
            text = "准备中…"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
        }
        val settingsLink = TextView(this).apply {
            text = "设置（API key）"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#2563EB"))
            setPadding(0, dp(20), 0, 0)
            setOnClickListener { showSettings(firstRun = false) }
        }
        val disclaimerLink = TextView(this).apply {
            text = "免责声明"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(10), 0, 0)
            setOnClickListener { showDisclaimer(requireAccept = false) }
        }
        splash.addView(settingsLink)
        splash.addView(disclaimerLink)
        splash.addView(statusText)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        splash.addView(progress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(16) })
        root.addView(splash, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 不再放悬浮齿轮：DSH 自己的界面里已经有设置（含模型/密钥），
        // 任何悬浮按钮都会和它重叠。设置只在启动页给一个文字入口，
        // 正常跑起来之后完全交给 DSH 自己。


        setContentView(root)
    }

    /**
     * 往页面注入一点样式：
     *   ① 点击高亮从系统蓝改成很淡的暗色（手机上点按钮不再闪蓝块）
     *   ② 字族对齐 DSH 的默认值，中文走 Noto/PingFang 一类，
     *      避免安卓默认字体和桌面版观感差太多
     */
    private fun injectStyle(view: WebView) {
        val css = """
            * { -webkit-tap-highlight-color: rgba(15, 23, 42, 0.10) !important; }
            :root {
              --dsh-font-family-text: system-ui, -apple-system, 'Segoe UI', Roboto,
                'PingFang SC', 'Hiragino Sans GB', 'Noto Sans SC', 'Microsoft YaHei',
                'Helvetica Neue', Helvetica, Arial, sans-serif;
              --dsw-font-family: system-ui, -apple-system, 'Segoe UI', Roboto,
                'PingFang SC', 'Hiragino Sans GB', 'Noto Sans SC', 'Microsoft YaHei',
                'Helvetica Neue', Helvetica, Arial, sans-serif;
            }
        """.trimIndent()

        val js = """
            (function () {
              try {
                var id = 'dsh-app-injected';
                var old = document.getElementById(id);
                if (old) old.remove();
                var s = document.createElement('style');
                s.id = id;
                s.textContent = ${jsString(css)};
                document.documentElement.appendChild(s);
              } catch (e) {}
            })();
        """.trimIndent()

        view.evaluateJavascript(js, null)
    }

    /** 把任意文本变成合法的 JS 字符串字面量 */
    private fun jsString(text: String): String {
        val sb = StringBuilder("\"")
        for (c in text) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun render(state: DshRuntime.State) {
        when (state) {
            is DshRuntime.State.Running -> {
                splash.visibility = View.GONE
                webView.visibility = View.VISIBLE
                if (loadedUrl != state.url) {
                    loadedUrl = state.url
                    webView.loadUrl(state.url)
                }
            }
            is DshRuntime.State.Starting -> {
                splash.visibility = View.VISIBLE
                webView.visibility = View.GONE
                progress.visibility = View.VISIBLE
                statusText.text = DshRuntime.detail.ifBlank { "启动中…" }
            }
            is DshRuntime.State.Failed -> {
                splash.visibility = View.VISIBLE
                webView.visibility = View.GONE
                progress.visibility = View.GONE
                statusText.text = "启动失败：" + state.message
            }
            is DshRuntime.State.Idle -> {
                splash.visibility = View.VISIBLE
                webView.visibility = View.GONE
                progress.visibility = View.GONE
                statusText.text = "点右上角 ⚙ 添加 API key"
            }
        }
    }

    /* ---------------- 多 key 管理 ---------------- */

    private data class KeyEntry(val name: String, val key: String)

    private fun loadKeys(): MutableList<KeyEntry> {
        val raw = prefs().getString("keys_json", "").orEmpty()
        val out = mutableListOf<KeyEntry>()
        if (raw.isNotBlank()) {
            runCatching {
                val arr = org.json.JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    out.add(KeyEntry(o.optString("name"), o.optString("key")))
                }
            }
        }
        if (out.isEmpty()) {
            val old = prefs().getString("api_key", "").orEmpty()
            if (old.isNotBlank()) out.add(KeyEntry("默认", old))
        }
        return out
    }

    private fun saveKeys(list: List<KeyEntry>) {
        val arr = org.json.JSONArray()
        list.forEach {
            arr.put(org.json.JSONObject().apply {
                put("name", it.name)
                put("key", it.key)
            })
        }
        prefs().edit().putString("keys_json", arr.toString()).apply()
    }

    private fun activeIndex(keys: List<KeyEntry>): Int {
        val i = prefs().getInt("active_key", 0)
        return if (i in keys.indices) i else 0
    }

    private fun mask(key: String): String =
        if (key.length <= 12) key else key.take(6) + "…" + key.takeLast(4)

    private fun showSettings(firstRun: Boolean) {
        val keys = loadKeys()
        var selected = activeIndex(keys)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderList() {
            listBox.removeAllViews()
            if (keys.isEmpty()) {
                listBox.addView(TextView(this).apply {
                    text = "还没有 key，点「添加」"
                    textSize = 13f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(0, dp(8), 0, dp(8))
                })
                return
            }
            keys.forEachIndexed { index, entry ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(12), 0, dp(12))
                }
                row.addView(android.widget.RadioButton(this).apply {
                    isChecked = index == selected
                    setOnClickListener { selected = index; renderList() }
                })
                val label = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(2), 0, 0, 0)
                }
                label.addView(TextView(this).apply {
                    text = entry.name.ifBlank { "key ${index + 1}" }
                    textSize = 15f
                    setTextColor(Color.parseColor("#0F172A"))
                })
                label.addView(TextView(this).apply {
                    text = mask(entry.key)
                    textSize = 12f
                    setTextColor(Color.parseColor("#94A3B8"))
                })
                row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.setOnLongClickListener {
                    AlertDialog.Builder(this)
                        .setTitle("删除这个 key？")
                        .setMessage(entry.name.ifBlank { mask(entry.key) })
                        .setPositiveButton("删除") { _, _ ->
                            keys.removeAt(index)
                            if (selected >= keys.size) selected = (keys.size - 1).coerceAtLeast(0)
                            saveKeys(keys)
                            renderList()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                    true
                }
                listBox.addView(row)
            }
        }
        renderList()

        val wrapper = ScrollView(this).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(listBox)
            listBox.addView(TextView(this@MainActivity).apply {
                text = "长按可删除。工作区：${File(filesDir, "work").absolutePath}\n" +
                    "跑命令需要在 DSH 里切到「完全访问」，那会关掉沙箱保护。"
                textSize = 11f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(16), 0, 0)
            })
        }

        fun addKeyDialog() {
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(4), dp(20), 0)
            }
            val nameInput = EditText(this).apply {
                hint = "名字（可选）"
                textSize = 14f
                isSingleLine = true
            }
            val keyInput = EditText(this).apply {
                hint = "sk-..."
                textSize = 14f
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT
            }
            v.addView(nameInput)
            v.addView(keyInput)
            AlertDialog.Builder(this)
                .setTitle("添加 key")
                .setView(v)
                .setPositiveButton("保存") { _, _ ->
                    val k = keyInput.text.toString().trim()
                    if (k.isNotBlank()) {
                        keys.add(KeyEntry(nameInput.text.toString().trim(), k))
                        selected = keys.size - 1
                        saveKeys(keys)
                        renderList()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        AlertDialog.Builder(this)
            .setTitle(if (firstRun) "首次使用：填一个 key（可跳过）" else "设置")
            .setView(wrapper)
            .setPositiveButton(if (firstRun) "启动" else "保存并重启") { _, _ ->
                if (keys.isEmpty()) {
                    Toast.makeText(this, "先添加一个 key，或点「跳过」", Toast.LENGTH_SHORT).show()
                    addKeyDialog()
                    return@setPositiveButton
                }
                saveKeys(keys)
                prefs().edit().putInt("active_key", selected).apply()
                DshRuntime.restart(this, keys[selected].key)
            }
            .setNeutralButton("添加") { _, _ -> addKeyDialog() }
            .setNegativeButton(if (firstRun) "跳过，稍后在 DSH 里配" else "取消") { _, _ ->
                if (firstRun) {
                    // 不注入 key，让用户直接进 DSH，用 DSH 自己的「设置 → 模型」配置
                    DshRuntime.ensureStarted(this, "")
                }
            }
            .show()
    }
}
