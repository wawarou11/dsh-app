package com.dsh.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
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
    private var popupView: WebView? = null
    private var popupClose: View? = null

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
        val setupDone = prefs().getBoolean("setup_done", false)
        if (keys.isEmpty() && !setupDone) {
            render(DshRuntime.State.Idle)
            showSettings(firstRun = true)
        } else if (keys.isEmpty()) {
            // 用户之前选了"跳过，稍后在 DSH 里配"：key 存在 DSH 自己的配置里，
            // App 这边没有，不能每次都再弹一次首次设置。
            DshRuntime.ensureStarted(this, "")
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
        popupView?.let { pv ->
            if (pv.canGoBack()) pv.goBack() else closePopup()
            return
        }
        if (::webView.isInitialized && webView.visibility == View.VISIBLE && webView.canGoBack()) {
            webView.goBack()
        } else {
            moveTaskToBack(true)
        }
    }

    /** 承接 window.open：DSH 的账号登录会开一个 about:blank 弹窗再跳授权页。 */
    private fun openPopupWindow(resultMsg: Message): Boolean {
        val transport = (resultMsg.obj as? WebView.WebViewTransport) ?: return false
        val popup = WebView(this)
        popup.setBackgroundColor(Color.WHITE)
        popup.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }
        popup.webViewClient = object : WebViewClient() {}
        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                closePopup()
            }

            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
            ): Boolean {
                if (resultMsg == null) return false
                return openPopupWindow(resultMsg)
            }
        }
        closePopup()
        popupView = popup
        root.addView(popup, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val close = TextView(this).apply {
            text = "关闭"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC334155"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { closePopup() }
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END)
        lp.setMargins(0, dp(28), dp(10), 0)
        root.addView(close, lp)
        popupClose = close
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    private fun closePopup() {
        popupView?.let { pv ->
            runCatching { root.removeView(pv) }
            runCatching { pv.destroy() }
        }
        popupView = null
        popupClose?.let { runCatching { root.removeView(it) } }
        popupClose = null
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
                // DSH 的账号登录用 window.open 弹窗；不打开多窗口支持，弹窗会被吞掉
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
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
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    if (resultMsg == null) return false
                    return openPopupWindow(resultMsg)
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
                text = "跨 App 能力（adb）：打开开发者选项 → 无线调试"
                textSize = 13f
                setTextColor(Color.parseColor("#0369A1"))
                setPadding(0, dp(14), 0, 0)
                setOnClickListener { openDeveloperSettings() }
            })
            listBox.addView(TextView(this@MainActivity).apply {
                text = "连接本机 adb（无线调试配对 / 调试端口）"
                textSize = 13f
                setTextColor(Color.parseColor("#0369A1"))
                setPadding(0, dp(8), 0, 0)
                setOnClickListener { showAdbConnect() }
            })
            listBox.addView(TextView(this@MainActivity).apply {
                text = "备份会话与工作区（存到 dsh 目录之外的 backup）"
                textSize = 13f
                setTextColor(Color.parseColor("#0369A1"))
                setPadding(0, dp(10), 0, 0)
                setOnClickListener { backupData() }
            })
            listBox.addView(TextView(this@MainActivity).apply {
                text = "从备份恢复会话与工作区"
                textSize = 13f
                setTextColor(Color.parseColor("#0369A1"))
                setPadding(0, dp(8), 0, 0)
                setOnClickListener { restoreData() }
            })
            listBox.addView(TextView(this@MainActivity).apply {
                text = "重置运行环境（重新解压，保留会话与工作区）"
                textSize = 13f
                setTextColor(Color.parseColor("#B91C1C"))
                setPadding(0, dp(10), 0, 0)
                setOnClickListener { confirmResetRuntime() }
            })
            listBox.addView(TextView(this@MainActivity).apply {
                text = "查看 / 清理私有目录里的额外文件（更新残留、缓存）"
                textSize = 13f
                setTextColor(Color.parseColor("#B91C1C"))
                setPadding(0, dp(14), 0, 0)
                setOnClickListener { showStorageInspector() }
            })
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
                prefs().edit().putInt("active_key", selected)
                    .putBoolean("setup_done", true).apply()
                DshRuntime.restart(this, keys[selected].key)
            }
            .setNeutralButton("添加") { _, _ -> addKeyDialog() }
            .setNegativeButton(if (firstRun) "跳过，稍后在 DSH 里配" else "取消") { _, _ ->
                if (firstRun) {
                    // 不注入 key，让用户直接进 DSH，用 DSH 自己的「设置 → 模型」配置
                    prefs().edit().putBoolean("setup_done", true).apply()
                    DshRuntime.ensureStarted(this, "")
                }
            }
            .show()
    }

    /**
     * 列出应用私有目录里的条目（名称/大小/时间），允许删掉可疑的大文件。
     * 用途：DSH 的"检查更新"可能悄悄下了一个包到私有目录，这里能看见并清掉。
     * 受保护的目录（运行环境、工作区、家目录、bash 软链）不允许删。
     */
    private fun showStorageInspector() {
        val protectedNames = setOf("dsh", "home", "work", "bin", "tmp", "cacert.pem", "dsh.log")
        val entries = mutableListOf<File>()
        File(filesDir, "cache").listFiles()?.let { entries.addAll(it) }
        filesDir.listFiles()?.let { entries.addAll(it.filter { f -> f.name !in protectedNames }) }
        // DSH 自己的家目录里也可能有更新残留
        File(filesDir, "home/.dsh").listFiles()?.let { d ->
            d.filter { it.name.contains("update", true) || it.name.contains("download", true) }
                .forEach { entries.add(it) }
        }

        if (entries.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("私有目录很干净")
                .setMessage("没发现运行环境以外的文件（更新残留、缓存都没有）。")
                .setPositiveButton("好", null)
                .show()
            return
        }

        val box = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(list)

        fun sizeText(f: File): String {
            val bytes = if (f.isDirectory) {
                f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            } else f.length()
            return when {
                bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
                bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
                else -> "$bytes B"
            }
        }

        fun rebuild() {
            list.removeAllViews()
            if (entries.isEmpty()) {
                list.addView(TextView(this).apply { text = "已清空" })
                return
            }
            entries.sortedByDescending { it.length() }.forEach { f ->
                val row = TextView(this).apply {
                    text = "${f.name}   ${sizeText(f)}   点击删除"
                    textSize = 14f
                    setPadding(0, dp(12), 0, dp(12))
                    setTextColor(Color.parseColor("#0F172A"))
                    setOnClickListener {
                        val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "已删除 ${f.name}" else "删除失败：${f.name}",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (ok) {
                            entries.remove(f)
                            rebuild()
                        }
                    }
                }
                list.addView(row)
            }
        }
        rebuild()

        AlertDialog.Builder(this)
            .setTitle("私有目录里的额外文件")
            .setView(box)
            .setPositiveButton("关闭", null)
            .setNeutralButton("全删") { _, _ ->
                var n = 0
                entries.toList().forEach { f ->
                    val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
                    if (ok) { entries.remove(f); n++ }
                }
                Toast.makeText(this, "删了 $n 个", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
    /** 跳到系统的开发者选项（无线调试在里面）。 */
    private fun openDeveloperSettings() {
        val tries = listOf(
            android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            android.provider.Settings.ACTION_SETTINGS,
        )
        for (action in tries) {
            try {
                startActivity(android.content.Intent(action).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Throwable) {
            }
        }
        Toast.makeText(this, "系统没有可跳转的设置页", Toast.LENGTH_SHORT).show()
    }

    /* ---------------- 本机 adb 配对 / 连接 ---------------- */

    /** 跑 APK 里那个 libadb.so，返回输出（同步，调用方放在后台线程）。 */
    private fun runAdb(vararg args: String): String {
        val adbBin = File(applicationInfo.nativeLibraryDir, "libadb.so")
        if (!adbBin.exists()) return "没有 libadb.so"
        val home = File(filesDir, "home").apply { mkdirs() }
        val pb = ProcessBuilder(listOf(adbBin.absolutePath) + args).apply {
            directory(home)
            environment()["HOME"] = home.absolutePath
            environment()["LD_LIBRARY_PATH"] = applicationInfo.nativeLibraryDir
            environment()["PATH"] = File(filesDir, "bin").absolutePath + ":/system/bin:/system/xbin"
            redirectErrorStream(true)
        }
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out.trim()
    }

    /** 「连接本机 adb」：配对 + 连接 + 看状态。 */
    private fun showAdbConnect() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }

        fun field(hint: String): EditText = EditText(this).apply {
            this.hint = hint
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
        }

        box.addView(TextView(this).apply {
            text = "开发者选项 → 无线调试 → 使用配对码配对设备\n" +
                "手机上会显示：配对端口 / 配对码 / 调试端口（IP 地址和端口）"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, 0, 0, dp(8))
        })
        val pairPort = field("配对端口（例 37821，只有首次配对要填）")
        val pairCode = field("配对码（六位，只有首次配对要填）")
        val debugPort = field("调试端口（例 41213，每次连接要填）")
        box.addView(pairPort)
        box.addView(pairCode)
        box.addView(debugPort)

        fun runAndReport(task: () -> String) {
            Thread {
                val msg = runCatching { task() }.getOrElse { "出错：" + it.message }
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("adb")
                        .setMessage(msg.ifBlank { "(无输出)" })
                        .setPositiveButton("好", null)
                        .show()
                }
            }.start()
        }

        AlertDialog.Builder(this)
            .setTitle("连接本机 adb")
            .setView(box)
            .setPositiveButton("配对并连接") { _, _ ->
                val pp = pairPort.text.toString().trim()
                val pc = pairCode.text.toString().trim()
                val dp2 = debugPort.text.toString().trim()
                if (dp2.isEmpty()) {
                    Toast.makeText(this, "填一下调试端口", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                runAndReport {
                    val sb = StringBuilder()
                    if (pp.isNotEmpty() && pc.isNotEmpty()) {
                        sb.append(runAdb("pair", "127.0.0.1:$pp", pc)).append('\n')
                    }
                    sb.append(runAdb("connect", "127.0.0.1:$dp2")).append('\n')
                    sb.append(runAdb("devices"))
                    sb.toString()
                }
            }
            .setNeutralButton("只看状态") { _, _ ->
                runAndReport { runAdb("devices") }
            }
            .setNegativeButton("断开") { _, _ ->
                runAndReport {
                    val sb = StringBuilder()
                    sb.append(runAdb("disconnect")).append('\n')
                    sb.append(runAdb("devices"))
                    sb.toString()
                }
            }
            .show()
    }

    /** 删掉解压出来的运行环境，让下次启动从 APK 里重新解压（补丁回到位）。 */
    private fun confirmResetRuntime() {
        AlertDialog.Builder(this)
            .setTitle("重置运行环境？")
            .setMessage(
                "会删掉 files/dsh（解压出来的 DSH，含被官方更新覆盖过的文件），" +
                    "下次启动重新从 APK 解压。\n\n" +
                    "会话（files/home/.dsh）和工作区（files/work）不动。"
            )
            .setPositiveButton("重置") { _, _ ->
                DshRuntime.stop()
                val dsh = File(filesDir, "dsh")
                val ok = if (dsh.exists()) dsh.deleteRecursively() else true
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "已删除运行环境，重新打开 App 会解压" else "删除失败，可能有文件占用",
                    Toast.LENGTH_LONG
                ).show()
                render(DshRuntime.State.Idle)
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /* ---------------- 备份 / 恢复 ---------------- */
    // 备份目录在 App 的外部存储里：/sdcard/Android/data/<pkg>/files/backup
    // 它不在 files/dsh 下，DSH 更新重建运行环境时不会被动到。

    private fun backupDir(): File = File(getExternalFilesDir(null), "backup")

    private fun copyTree(src: File, dst: File): Long {
        if (!src.exists()) return 0
        var bytes = 0L
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { bytes += copyTree(it, File(dst, it.name)) }
        } else {
            dst.parentFile?.mkdirs()
            src.inputStream().use { i -> dst.outputStream().use { o -> bytes += i.copyTo(o) } }
        }
        return bytes
    }

    private fun backupData() {
        Thread {
            val dir = backupDir()
            dir.deleteRecursively()
            dir.mkdirs()
            var total = 0L
            total += copyTree(File(filesDir, "home"), File(dir, "home"))
            total += copyTree(File(filesDir, "work"), File(dir, "work"))
            val msg = "备份完成：%.1f MB\n%s".format(total / 1048576.0, dir.absolutePath)
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("已备份")
                    .setMessage(msg)
                    .setPositiveButton("好", null)
                    .show()
            }
        }.start()
    }

    private fun restoreData() {
        val dir = backupDir()
        if (!dir.exists()) {
            Toast.makeText(this, "还没有备份", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("从备份恢复？")
            .setMessage("会把备份里的 home / work 覆盖回应用私有目录。当前数据会被替换。")
            .setPositiveButton("恢复") { _, _ ->
                Thread {
                    DshRuntime.stop()
                    var total = 0L
                    total += copyTree(File(dir, "home"), File(filesDir, "home"))
                    total += copyTree(File(dir, "work"), File(filesDir, "work"))
                    val msg = "恢复完成：%.1f MB".format(total / 1048576.0)
                    runOnUiThread {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        render(DshRuntime.State.Idle)
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}