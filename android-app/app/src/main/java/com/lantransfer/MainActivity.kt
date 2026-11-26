package com.lantransfer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.zxing.integration.android.IntentIntegrator
import com.lantransfer.databinding.ActivityMainBinding
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

class MainActivity : AppCompatActivity() {
    companion object { private const val TAG = "LanTransfer/Main" }

    private lateinit var binding: ActivityMainBinding
    private var api: ApiClient? = null
    // 必须带异常处理器：否则后台任何异常都会直接杀掉进程（表现为闪退）
    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "后台任务异常", t)
        }
    )
    private lateinit var adapter: FileAdapter
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 外观：自定义背景（只存本机 Uri，不参与传输逻辑） */
    private val appearancePrefs by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private val pickBackground = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // 某些文件管理器不支持持久授权，本次仍可用
            }
            appearancePrefs.edit().putString("bg_uri", uri.toString()).apply()
            applyBackground()
            Toast.makeText(this, getString(R.string.toast_bg_updated), Toast.LENGTH_SHORT).show()
        }
    }

    /** 是否有传输任务在进行（上传或下载）——防止中途切连接 / 重复下载；但上传中允许继续选文件追加 */
    private val hasActiveTransfer: Boolean
        get() = opRunning || uploadQueue.isNotEmpty() || activeUploadJobs.isNotEmpty()
    private var opRunning = false
    private var lastProgressAt = 0L
    private var lastRateAt = 0L
    private var lastRateDone = 0L

    /** 空间选择：空字符串表示「全部空间」（保持旧行为） */
    private var currentSpace = ""
    private var currentSpaceReadOnly = false
    private var spaceList: List<SpaceInfo> = emptyList()
    // 注意：不能在字段初始化阶段调用 getString()。
    // Activity 的字段初始化发生在构造函数里，此时 attach() 尚未执行、getResources() 为 null，
    // 会抛 NullPointerException，且崩在 onCreate 之前，任何 try/catch 都拦不到。
    private val spaceNames = mutableListOf<String>()
    private lateinit var spaceAdapter: ArrayAdapter<String>

    /** 局域网 UDP 自动发现的设备 */
    private val deviceList = mutableListOf<DiscoveredService>()
    private val deviceNames = mutableListOf<String>()
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private var discovering = false
    private val discovery by lazy { LanDiscovery(this) }

    /** 同时上传的文件数上限（与服务端 UPLOAD_LIMIT=4 对齐） */
    private val uploadConcurrency = 4

    /** 上传队列：边传边选追加到这里；每个元素包含可选的子目录路径（用于文件夹上传） */
    private data class UploadTask(val uri: Uri, val name: String, val size: Long,
                                  val subdir: String = "", val space: String = "")

    /** 队列 & 活跃任务；用线程安全容器，非挂起场景也能直接读 */
    private val uploadQueue = java.util.Collections.synchronizedList(mutableListOf<UploadTask>())
    private val activeUploadJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())
    private val pendingCount = AtomicLong(0L)     // 已入队但未完成的文件总数
    private val doneCount = AtomicLong(0L)       // 已完成（成功+失败）的文件总数
    private val failedList = java.util.Collections.synchronizedList(mutableListOf<Uri>())
    private val totalBytesAll = AtomicLong(0L)   // 所有已入队文件的大小总和（累计）
    private val sentBytesAll = AtomicLong(0L)    // 所有活跃任务累计已发送字节

    /** 当前活跃上传的文件（用于状态栏显示，取第一个即可） */
    @Volatile private var activeUploadingName: String = ""

    /** 下载到应用专属外部存储 —— 所有 Android 版本都无需任何权限就能读写 */
    private val downloadDir: File by lazy {
        // getExternalFilesDir 返回的路径形如 /storage/emulated/0/Android/data/com.lantransfer/files/Download/
        getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(filesDir, "Download")
    }

    /** 当前手机分区：downloadDir 下的子文件夹名，空串 = 默认目录 */
    private var localSpace: String
        get() = getSharedPreferences("lantransfer", MODE_PRIVATE).getString("local_space", "") ?: ""
        set(value) = getSharedPreferences("lantransfer", MODE_PRIVATE).edit()
            .putString("local_space", value).apply()

    /** 下载实际保存目录 = 默认目录 / 当前手机分区 */
    private fun currentDownloadDir(): File {
        val base = downloadDir.apply { mkdirs() }
        val s = localSpace
        val dir = if (s.isEmpty()) base else File(base, s)
        dir.mkdirs()
        return dir
    }

    private fun localSpaceLabel(): String =
        localSpace.ifEmpty { getString(R.string.local_space_default) }

    private val pickLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uris = mutableListOf<Uri>()
            result.data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty()) result.data?.data?.let { uris.add(it) }
            if (uris.isNotEmpty()) {
                val tasks = uris.map { UploadTask(it, getFileName(it) ?: "unknown", getFileSize(it)) }
                chooseUploadSpace(tasks)
            }
        }
    }

    /** 选文件夹入口：返回 document tree root，我们递归遍历得到带相对路径的文件列表 */
    private val pickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { rootUri: Uri? ->
        if (rootUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    rootUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {}
            scope.launch {
                val tasks = collectFolderFiles(rootUri)
                if (tasks.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity,
                            getString(R.string.pick_folder_empty), Toast.LENGTH_SHORT).show()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity,
                            getString(R.string.folder_found_toast, tasks.size), Toast.LENGTH_SHORT).show()
                        chooseUploadSpace(tasks)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 一加/OxygenOS 某些机型在主题或 View 初始化时会炸，
        // 把 onCreate 整体包一层，避免直接闪退；错误会显示在屏幕上
        try {
            realOnCreate(savedInstanceState)
        } catch (t: Throwable) {
            Log.e(TAG, "onCreate crashed", t)
            showFatalError(t)
        }
    }

    /** 致命错误兜底：不闪退，把栈显示在屏幕上让用户能反馈 */
    private fun showFatalError(t: Throwable) {
        val text = buildString {
            append("LanTransfer 启动失败\n\n")
            appendLine("机型：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            appendLine("系统：Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
            appendLine("异常：${t.javaClass.simpleName}: ${t.message}")
            appendLine()
            append(Log.getStackTraceString(t))
        }
        setContentView(android.widget.TextView(this).apply {
            setBackgroundColor(0xFF101427.toInt())
            setTextColor(0xFFF5F5F5.toInt())
            textSize = 11f
            setPadding(32, 32, 32, 32)
            setTextIsSelectable(true)
            this.text = text
        })
    }

    /**
     * 上次若崩溃过，在界面就绪后提示。
     * 必须放在 super.onCreate / setContentView 之后，否则 AlertDialog 拿不到窗口 token，
     * 会在提示弹窗上二次崩溃，形成"每次打开都闪退"的死循环。
     */
    private fun showLastCrashIfAny() {
        val sp = getSharedPreferences("lantransfer", MODE_PRIVATE)
        if (!sp.getBoolean("has_crash", false)) return
        val last = sp.getString("last_crash", "") ?: ""
        sp.edit().putBoolean("has_crash", false).remove("last_crash").apply()
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("上次启动崩溃")
            .setMessage(last)
            .setPositiveButton("知道了", null)
            .setNeutralButton("复制错误") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("crash", last))
            }
            .show()
    }

    private fun realOnCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 首次启动就准备好默认下载目录，新建分区时能有默认路径
        downloadDir.mkdirs()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = FileAdapter(emptyList(), { f -> downloadFile(f) }, { f -> confirmDelete(f) })
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.adapter = adapter

        spaceNames.clear()
        spaceNames.add(getString(R.string.space_all))
        spaceAdapter = ArrayAdapter(this, R.layout.item_spinner, spaceNames)
        spaceAdapter.setDropDownViewResource(R.layout.item_spinner)
        binding.spSpace.adapter = spaceAdapter
        binding.spSpace.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?,
                                        position: Int, id: Long) {
                applySpaceSelection(position, fromUser = true)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        deviceAdapter = ArrayAdapter(this, R.layout.item_spinner, deviceNames)
        deviceAdapter.setDropDownViewResource(R.layout.item_spinner)
        binding.spDevices.adapter = deviceAdapter
        binding.spDevices.isEnabled = false
        binding.spDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?,
                                        position: Int, id: Long) {
                val device = deviceList.getOrNull(position) ?: return
                binding.etUrl.setText(device.server)
                // 已经有口令时，点选设备即可直接连接
                if (binding.etToken.text.toString().isNotBlank() && !opRunning) connect()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.btnConnect.setOnClickListener { connect() }
        binding.btnUpload.setOnClickListener { pickFile() }
        binding.btnUploadFolder.setOnClickListener { pickFolder() }
        binding.btnScan.setOnClickListener { scan() }
        binding.btnDiscover.setOnClickListener { startDiscovery(false) }
        binding.btnOpenDownloads.setOnClickListener { showDownloadOptions() }
        binding.btnAppearance.setOnClickListener { showAppearanceDialog() }
        binding.btnNewSpace.setOnClickListener { showNewSpaceDialog() }
        applyBackground()

        // 记住上次地址与口令；有记录时自动重连
        val sp = getSharedPreferences("lantransfer", MODE_PRIVATE)
        val savedUrl = sp.getString("url", "") ?: ""
        val savedToken = sp.getString("token", "") ?: ""
        if (savedUrl.isNotEmpty()) binding.etUrl.setText(savedUrl)
        if (savedToken.isNotEmpty()) binding.etToken.setText(savedToken)
        if (savedUrl.isNotEmpty() && savedToken.isNotEmpty()) {
            binding.tvStatus.text = getString(R.string.status_reconnecting)
            connect()
        } else {
            binding.tvStatus.text = getString(R.string.status_not_connected)
        }

        // 没有历史地址时，连上 Wi-Fi 后自动扫描局域网设备
        if (savedUrl.isEmpty()) startDiscovery(true)

        // 上次崩溃摘要：等首帧渲染完成后再弹，确保窗口 token 已就绪
        mainHandler.post { showLastCrashIfAny() }
    }

    // --------------------------------------------------------------------------- #
    // 外观：自定义背景（只影响界面，不影响传输）
    // --------------------------------------------------------------------------- #
    private fun showAppearanceDialog() {
        val items = arrayOf(getString(R.string.dlg_pick_bg), getString(R.string.dlg_reset_bg), getString(R.string.dlg_language))
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_appearance_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickBackground.launch(arrayOf("image/*"))
                    1 -> {
                        appearancePrefs.edit().remove("bg_uri").apply()
                        applyBackground()
                        Toast.makeText(this, getString(R.string.toast_bg_reset), Toast.LENGTH_SHORT).show()
                    }
                    2 -> showLanguageDialog()
                }
            }
            .show()
    }

    /** 手动覆盖语言（AppCompatDelegate 持久化；空标签 = 跟随系统） */
    private fun showLanguageDialog() {
        val tags = arrayOf("", "zh-CN", "zh-TW", "en", "ja", "ko", "es", "ru")
        val labels = arrayOf(
            getString(R.string.language_follow_system),
            "简体中文", "繁體中文", "English", "日本語", "한국어", "Español", "Русский"
        )
        val current = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val checked = tags.indexOfFirst {
            it.isNotEmpty() && current.lowercase().startsWith(it.lowercase())
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_language)
            .setSingleChoiceItems(labels, if (checked >= 0) checked else 0) { dialog, which ->
                if (tags[which].isEmpty()) {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
                } else {
                    AppCompatDelegate.setApplicationLocales(
                        LocaleListCompat.forLanguageTags(tags[which]))
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applyBackground() {
        val uriString = appearancePrefs.getString("bg_uri", null)
        if (uriString.isNullOrEmpty()) {
            binding.imgBackground.setImageDrawable(null)
            binding.bgDim.alpha = 0f
            return
        }
        binding.bgDim.alpha = 0.45f
        val uri = Uri.parse(uriString)
        Thread {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                var sample = 1
                while (bounds.outWidth > 0 && bounds.outWidth / (sample * 2) >= 900) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bitmap = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) binding.imgBackground.setImageBitmap(bitmap)
                }
            } catch (_: Exception) {
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        binding.imgBackground.setImageDrawable(null)
                        binding.bgDim.alpha = 0f
                        Toast.makeText(this, getString(R.string.toast_bg_invalid),
                            Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    // --------------------------------------------------------------------------- #
    // 局域网 UDP 自动发现
    // --------------------------------------------------------------------------- #
    private fun startDiscovery(auto: Boolean) {
        if (discovering) return
        discovering = true
        binding.btnDiscover.isEnabled = false
        binding.btnDiscover.text = getString(R.string.btn_scanning)
        binding.tvDiscoverHint.text =
            if (auto) getString(R.string.discover_scanning_auto) else getString(R.string.discover_scanning)
        scope.launch {
            val list = discovery.scan(if (auto) 5000L else 4000L)
            withContext(Dispatchers.Main) {
                discovering = false
                binding.btnDiscover.isEnabled = true
                binding.btnDiscover.text = getString(R.string.btn_scan)
                applyDevices(list, auto)
            }
        }
    }

    private fun applyDevices(list: List<DiscoveredService>, auto: Boolean) {
        deviceList.clear()
        deviceList.addAll(list)
        deviceNames.clear()
        if (list.isEmpty()) {
            deviceNames.add(getString(R.string.device_none))
        } else {
            for (item in list) {
                deviceNames.add("${item.ip}:${item.port}  v${item.version.ifEmpty { "?" }}")
            }
        }
        deviceAdapter.notifyDataSetChanged()
        binding.spDevices.isEnabled = list.isNotEmpty()
        if (list.isNotEmpty()) {
            binding.spDevices.setSelection(0)
            binding.etUrl.setText(list[0].server)
            binding.tvDiscoverHint.text = getString(R.string.discover_found_hint, list.size)
            if (auto) {
                Toast.makeText(this, getString(R.string.discover_found_toast, list.size),
                    Toast.LENGTH_SHORT).show()
            }
        } else {
            binding.tvDiscoverHint.text = if (auto) {
                getString(R.string.discover_empty_auto)
            } else {
                getString(R.string.discover_empty_manual)
            }
            if (!auto) {
                Toast.makeText(this, getString(R.string.discover_empty_toast),
                    Toast.LENGTH_SHORT).show()
            }
        }
    }

    // --------------------------------------------------------------------------- #
    // 扫码
    // --------------------------------------------------------------------------- #
    private fun scan() {
        IntentIntegrator(this)
            .setPrompt(getString(R.string.scan_prompt))
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setOrientationLocked(false)
            .setCaptureActivity(QrScanActivity::class.java)
            .initiateScan()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IntentIntegrator.REQUEST_CODE) {
            val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
            if (result != null && result.contents != null) {
                handleScanResult(result.contents)
            }
        }
    }

    private fun handleScanResult(text: String) {
        val uri = Uri.parse(text)
        val host = uri.host
        if (host.isNullOrBlank()) {
            Toast.makeText(this, getString(R.string.scan_bad_qr), Toast.LENGTH_SHORT).show()
            return
        }
        val scheme = if (uri.scheme?.lowercase() == "http") "http" else "https"
        val port = if (uri.port > 0) uri.port else 8765
        val token = uri.getQueryParameter("k") ?: ""
        val base = "$scheme://$host:$port"
        binding.etUrl.setText(base)
        binding.etToken.setText(token)
        if (token.isEmpty()) {
            Toast.makeText(this, getString(R.string.scan_no_token), Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, getString(R.string.scan_ok, base), Toast.LENGTH_SHORT).show()
        connect()
    }

    // --------------------------------------------------------------------------- #
    // 连接
    // --------------------------------------------------------------------------- #
    private fun connect() {
        if (hasActiveTransfer) {
            Toast.makeText(this, getString(R.string.busy), Toast.LENGTH_SHORT).show()
            return
        }
        val url = binding.etUrl.text.toString().trim().trimEnd('/')
        var token = binding.etToken.text.toString().trim()

        if (url.isEmpty()) {
            Toast.makeText(this, getString(R.string.err_need_url),
                Toast.LENGTH_SHORT).show()
            return
        }

        // 如果用户贴了完整 URL，提取 token
        if (url.contains("?k=") && token.isEmpty()) {
            val parts = url.split("?k=")
            binding.etUrl.setText(parts[0].trimEnd('/'))
            token = parts.getOrNull(1) ?: ""
            binding.etToken.setText(token)
        }
        if (token.isEmpty()) {
            Toast.makeText(this, getString(R.string.err_need_token), Toast.LENGTH_SHORT).show()
            return
        }

        val api = ApiClient(url, token, this)
        binding.tvStatus.text = getString(R.string.status_connecting)

        scope.launch {
            var client = api
            var activeUrl = url
            var ok = client.testConnection()

            // 兼容：电脑端以 --no-tls 明文启动时，https 会握手失败；自动回退 http 再试一次
            if (!ok && !client.pinMismatch && !url.startsWith("http://", ignoreCase = true)) {
                val plainUrl = url.replaceFirst(
                    Regex("^https://", RegexOption.IGNORE_CASE), "http://")
                if (plainUrl != url) {
                    val plainClient = ApiClient(plainUrl, token, this@MainActivity)
                    if (plainClient.testConnection()) {
                        client = plainClient
                        activeUrl = plainUrl
                        ok = true
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (ok) {
                    this@MainActivity.api = client
                    getSharedPreferences("lantransfer", MODE_PRIVATE)
                        .edit().putString("url", activeUrl).putString("token", token).apply()
                    binding.etUrl.setText(activeUrl)
                    binding.tvStatus.text = getString(R.string.status_connected)
                    currentSpace = ""
                    currentSpaceReadOnly = false
                    spaceList = emptyList()
                    spaceNames.clear()
                    spaceNames.add(getString(R.string.space_all))
                    spaceAdapter.notifyDataSetChanged()
                    loadSpaces()
                } else {
                    val msg = client.lastError ?: getString(R.string.err_connect)
                    binding.tvStatus.text = getString(R.string.status_failed)
                    if (client.pinMismatch) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(R.string.pin_title)
                            .setMessage(msg)
                            .setPositiveButton(R.string.pin_clear_reconnect) { _, _ ->
                                client.resetPin()
                                connect()
                            }
                            .setNegativeButton(getString(R.string.cancel), null)
                            .show()
                    } else {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun loadSpaces() {
        val api = api ?: return
        scope.launch {
            val spaces = api.listSpaces()
            withContext(Dispatchers.Main) {
                applySpaces(spaces)
                refreshFiles()
            }
        }
    }

    private fun applySpaces(spaces: List<SpaceInfo>) {
        spaceList = spaces
        spaceNames.clear()
        spaceNames.add(getString(R.string.space_all))
        for (space in spaces) {
            spaceNames.add(if (space.mode == "ro") "${space.name}${getString(R.string.space_ro_suffix)}" else space.name)
        }
        spaceAdapter.notifyDataSetChanged()
        val index = spaces.indexOfFirst { it.name == currentSpace }
        val target = if (index >= 0) index + 1 else 0
        if (binding.spSpace.selectedItemPosition == target) {
            applySpaceSelection(target, fromUser = false)
        } else {
            binding.spSpace.setSelection(target)
        }
    }

    private fun applySpaceSelection(position: Int, fromUser: Boolean) {
        if (position <= 0 || position > spaceList.size) {
            currentSpace = ""
            currentSpaceReadOnly = false
        } else {
            val space = spaceList[position - 1]
            currentSpace = space.name
            currentSpaceReadOnly = space.mode == "ro"
        }
        binding.btnUpload.isEnabled = !currentSpaceReadOnly
        if (fromUser && currentSpaceReadOnly) {
            Toast.makeText(this, getString(R.string.space_readonly_toast, currentSpace), Toast.LENGTH_SHORT).show()
        }
        if (api != null) refreshFiles()
    }

    // --------------------------------------------------------------------------- #
    // 新建分区：目录建在电脑上，手机只把路径发给服务端（不使用 SAF 选手机目录）
    // --------------------------------------------------------------------------- #
    /** 新建手机分区：分区就是手机里的文件夹，用来分类保存下载的文件，与电脑分区无关 */
    private fun showNewSpaceDialog() {
        downloadDir.mkdirs()
        val input = EditText(this).apply {
            hint = getString(R.string.hint_local_space_name)
        }
        val pathView = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF93A0C4.toInt())
            setTextIsSelectable(true)
        }

        fun refreshPath() {
            val name = input.text.toString().trim()
            // 未输入时显示默认路径，输入后显示将要创建的完整路径
            pathView.text = if (name.isEmpty()) "${downloadDir.absolutePath}/"
            else File(downloadDir, name).absolutePath
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshPath()
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        refreshPath()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(pathView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 16 })
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_new_local_space_title)
            .setMessage(R.string.dlg_new_local_space_msg)
            .setView(container)
            .setPositiveButton(R.string.btn_create) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty() || name.any { it in "\\/:*?\"<>|" }) {
                    Toast.makeText(this, getString(R.string.local_space_invalid),
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val dir = File(downloadDir, name)
                when {
                    dir.exists() -> Toast.makeText(this,
                        getString(R.string.local_space_exists), Toast.LENGTH_SHORT).show()
                    dir.mkdirs() -> {
                        localSpace = name
                        Toast.makeText(this, getString(R.string.local_space_created, name),
                            Toast.LENGTH_SHORT).show()
                    }
                    else -> Toast.makeText(this, getString(R.string.space_create_failed),
                        Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 没有全局口令时：明确提示，并给出填写口令的入口。 */
    private fun showTokenGuide(formDialog: AlertDialog?) {
        AlertDialog.Builder(this)
            .setTitle(R.string.need_token_title)
            .setMessage(R.string.need_token_msg)
            .setPositiveButton(R.string.goto_fill_token) { guide, _ ->
                guide.dismiss()
                formDialog?.dismiss()
                binding.etToken.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(binding.etToken, InputMethodManager.SHOW_IMPLICIT)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 服务端目录浏览器：逐级点进、返回上一级，只显示服务端允许的目录。 */
    private fun showBrowseDialog(startPath: String, target: EditText) {
        val api = this.api ?: return
        val view = layoutInflater.inflate(R.layout.dialog_browse_dirs, null)
        val tvPath = view.findViewById<TextView>(R.id.tvBrowsePath)
        val tvHint = view.findViewById<TextView>(R.id.tvBrowseHint)
        val rootBar = view.findViewById<LinearLayout>(R.id.llBrowseRoots)
        val listView = view.findViewById<ListView>(R.id.lvBrowseDirs)
        val entries = mutableListOf<DirEntry>()
        val labels = mutableListOf<String>()
        val listAdapter = ArrayAdapter(this, R.layout.item_spinner, labels)
        listView.adapter = listAdapter
        var current = ""
        var parent = ""

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dlg_browse_title)
            .setView(view)
            .setPositiveButton(R.string.browse_pick, null)
            .setNeutralButton(R.string.browse_up, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        var load: (String) -> Unit = {}

        fun render(listing: DirListing) {
            current = listing.path
            parent = listing.parent
            tvPath.text = listing.path
            val state = if (listing.writable) getString(R.string.browse_writable)
            else getString(R.string.browse_readonly)
            tvHint.text = getString(
                if (listing.truncated) R.string.browse_truncated else R.string.browse_hint,
                listing.dirs.size, state)
            entries.clear()
            entries.addAll(listing.dirs)
            labels.clear()
            for (entry in entries) {
                labels.add(
                    if (entry.writable) getString(R.string.browse_dir_rw, entry.name)
                    else getString(R.string.browse_dir_ro, entry.name))
            }
            listAdapter.notifyDataSetChanged()
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = parent.isNotEmpty()

            rootBar.removeAllViews()
            for (root in listing.roots) {
                val chip = Button(this)
                chip.text = root
                chip.textSize = 12f
                chip.setTextColor(0xFF5B8CFF.toInt())
                chip.minWidth = 0
                chip.minimumWidth = 0
                chip.setPadding(28, 0, 28, 0)
                chip.backgroundTintList = ColorStateList.valueOf(0xFF232A44.toInt())
                chip.setOnClickListener { load(root) }
                rootBar.addView(chip)
            }
        }

        load = { path ->
            tvHint.text = getString(R.string.browse_loading)
            scope.launch {
                val listing = api.listDirs(path)
                val error = api.lastError
                withContext(Dispatchers.Main) {
                    if (listing == null) {
                        tvHint.text = error ?: getString(R.string.browse_failed)
                    } else {
                        render(listing)
                    }
                }
            }
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val entry = entries.getOrNull(position) ?: return@setOnItemClickListener
            load(joinPath(current, entry.name))
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (current.isNotEmpty()) {
                    target.setText(current)
                    dialog.dismiss()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (parent.isNotEmpty()) load(parent)
            }
            load(startPath)
        }
        dialog.show()
    }

    private fun joinPath(parent: String, name: String): String {
        val sep = if (parent.contains('\\')) "\\" else "/"
        return parent.trimEnd('\\', '/') + sep + name
    }

    @Volatile private var refreshing = false

    private fun refreshFiles() {
        val api = api ?: return
        // 上一次刷新还没回来就跳过，避免定时刷新堆积请求
        if (refreshing) return
        refreshing = true
        val space = currentSpace
        scope.launch {
            try {
                val list = api.listFiles(space.ifEmpty { null })
                withContext(Dispatchers.Main) {
                    adapter.update(list)
                    binding.tvInfo.text = getString(R.string.files_info, space.ifEmpty { getString(R.string.space_all) }, list.size)
                    binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    if (list.isEmpty() && api.lastError != null) {
                        binding.tvStatus.text = api.lastError
                    }
                }
            } finally {
                refreshing = false
            }
        }
    }

    // --------------------------------------------------------------------------- #
    // 上传（SAF，不需要任何存储权限；支持多选批量）
    // --------------------------------------------------------------------------- #
    private fun pickFile() {
        api ?: run {
            Toast.makeText(this, getString(R.string.err_no_server), Toast.LENGTH_SHORT).show()
            return
        }
        if (currentSpaceReadOnly) {
            Toast.makeText(this, getString(R.string.space_readonly_toast, currentSpace),
                Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        pickLauncher.launch(Intent.createChooser(intent, getString(R.string.pick_files_title)))
    }

    private fun pickFolder() {
        api ?: run {
            Toast.makeText(this, getString(R.string.err_no_server), Toast.LENGTH_SHORT).show()
            return
        }
        if (currentSpaceReadOnly) {
            Toast.makeText(this, getString(R.string.space_readonly_toast, currentSpace),
                Toast.LENGTH_SHORT).show()
            return
        }
        pickFolderLauncher.launch(null)
    }

    /** 上传前选择「发送到哪个电脑分区」，默认选中当前浏览分区；只读分区不出现在选项里 */
    private fun chooseUploadSpace(tasks: List<UploadTask>) {
        if (api == null) {
            Toast.makeText(this, getString(R.string.err_no_server), Toast.LENGTH_SHORT).show()
            return
        }
        val writable = spaceList.filter { it.mode != "ro" }
        if (spaceList.isNotEmpty() && writable.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_writable_space), Toast.LENGTH_SHORT).show()
            return
        }
        if (writable.isEmpty()) {
            // 旧服务端没有分区概念，按当前空间直接上传
            enqueueUploadTasks(tasks, currentSpace)
            return
        }
        val names = writable.map { it.name }.toTypedArray()
        var checked = writable.indexOfFirst { it.name == currentSpace }
        if (checked < 0) checked = 0
        AlertDialog.Builder(this)
            .setTitle(R.string.upload_space_title)
            .setSingleChoiceItems(names, checked) { _, which -> checked = which }
            .setPositiveButton(R.string.btn_upload) { _, _ ->
                enqueueUploadTasks(tasks, writable[checked].name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 队列核心入口：把一批 UploadTask 入队，自动开始 drain 并发上传 */
    private fun enqueueUploadTasks(newTasks: List<UploadTask>, targetSpace: String = "") {
        val api = api ?: run {
            Toast.makeText(this, getString(R.string.err_no_server), Toast.LENGTH_SHORT).show()
            return
        }

        val valid = newTasks.filter { it.size > 0 }.map { it.copy(space = targetSpace) }
        if (valid.isEmpty()) {
            Toast.makeText(this, getString(R.string.busy), Toast.LENGTH_SHORT).show()
            return
        }

        val firstBatch = pendingCount.get() == 0L

        scope.launch {
            for (task in valid) {
                uploadQueue.add(task)
                pendingCount.incrementAndGet()
                totalBytesAll.addAndGet(max(task.size, 0L))
            }

            if (firstBatch) {
                withContext(Dispatchers.Main) {
                    showProgress(true)
                    binding.btnUpload.isEnabled = !currentSpaceReadOnly
                }
            } else {
                Toast.makeText(this@MainActivity,
                    getString(R.string.upload_queued, valid.size), Toast.LENGTH_SHORT).show()
            }

            drainUploadQueue(api)
        }
    }

    /**
     * 递归遍历 SAF 选择的文件夹，返回带相对路径的文件列表。
     * root 本身的名字作为 subdir 前缀，让整个文件夹上传后在电脑端保持子目录结构。
     */
    private suspend fun collectFolderFiles(rootUri: Uri): List<UploadTask> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(this@MainActivity, rootUri)
            ?: return@withContext emptyList()
        val rootName = root.name.orEmpty()
        val result = mutableListOf<UploadTask>()
        fun walk(df: DocumentFile, relPathFromRoot: String) {
            df.listFiles().forEach { child ->
                val childName = child.name ?: return@forEach
                val childRel = if (relPathFromRoot.isBlank()) childName
                else "$relPathFromRoot/$childName"
                if (child.isDirectory) {
                    walk(child, childRel)
                } else if (child.isFile) {
                    val size = child.length()
                    if (size > 0) {
                        val dirPart = childRel.substringBeforeLast('/')
                        val subdir = if (rootName.isNotBlank()) {
                            if (dirPart.isBlank()) rootName else "$rootName/$dirPart"
                        } else dirPart
                        result.add(UploadTask(child.uri!!, childName, size, subdir))
                    }
                }
            }
        }
        walk(root, "")
        result
    }

    /** 从队列里取任务启动，直到活跃数达到 uploadConcurrency；任务完成时也会回调此函数补位 */
    private suspend fun drainUploadQueue(api: ApiClient) {
        while (true) {
            val task = if (activeUploadJobs.size >= uploadConcurrency) null
            else uploadQueue.removeFirstOrNull()
            if (task == null) break

            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                runUploadTask(api, task, task.space.takeIf { it.isNotEmpty() })
            }
            activeUploadJobs.add(job)
            job.invokeOnCompletion {
                activeUploadJobs.remove(job)
                scope.launch { drainUploadQueue(api) }
            }
        }

        if (uploadQueue.isEmpty() && activeUploadJobs.isEmpty()) {
            finishUploadBatch(api)
        }
    }

    private suspend fun runUploadTask(api: ApiClient, task: UploadTask, space: String?) {
        var lastSentLocal = 0L  // 当前这个任务已发送字节
        try {
            activeUploadingName = task.name
            withContext(Dispatchers.Main) {
                binding.tvStatus.text = getString(R.string.uploading_name, task.name)
            }

            contentResolver.openInputStream(task.uri)?.use { input ->
                val ok = api.uploadFileSmart(task.name, input, task.size, space,
                    task.subdir.ifBlank { null }) { done, _ ->
                    val delta = done - lastSentLocal
                    lastSentLocal = done
                    sentBytesAll.addAndGet(delta)
                    updateOverallProgress()
                }
                if (ok) {
                    // 每个文件传完立即刷新文件列表，让用户立刻看到刚传好的文件
                    refreshFiles()
                } else {
                    failedList.add(task.uri)
                }
            } ?: run {
                api.lastError = "无法打开文件"
                failedList.add(task.uri)
            }
        } catch (e: Exception) {
            failedList.add(task.uri)
            api.lastError = e.message
        } finally {
            doneCount.incrementAndGet()
            pendingCount.decrementAndGet()
            updateOverallProgress()
        }
    }

    private var lastOverallProgressAt = 0L

    private fun updateOverallProgress() {
        val total = totalBytesAll.get()
        val done = sentBytesAll.get()
        val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
        val pending = pendingCount.get()
        val doneCnt = doneCount.get()
        val active = activeUploadJobs.size
        val now = System.currentTimeMillis()
        val label = if (pending > 0 || active > 0) {
            getString(R.string.upload_progress, doneCnt, doneCnt + pending + active)
        } else {
            getString(R.string.upload_done)
        }
        // 节流：每 200ms 最多刷新一次（但最后完成时立即刷）
        if (now - lastOverallProgressAt < 200 && pending > 0) return
        lastOverallProgressAt = now
        runOnUiThread {
            binding.progressBar.visibility = View.VISIBLE
            binding.progressBar.progress = pct
            val activePart = if (activeUploadingName.isNotBlank()) " · ${activeUploadingName}" else ""
            binding.tvStatus.text = "$label  $pct%${FileItem.formatSize(done)}/${FileItem.formatSize(total)}$activePart"
        }
    }

    private suspend fun finishUploadBatch(api: ApiClient) {
        val totalQueued = doneCount.get()
        val failed = failedList.size
        val succeeded = totalQueued - failed

        withContext(Dispatchers.Main) {
            showProgress(false)
            binding.btnUpload.isEnabled = !currentSpaceReadOnly

            // 重置状态
            uploadQueue.clear()
            activeUploadJobs.clear()
            pendingCount.set(0L)
            doneCount.set(0L)
            totalBytesAll.set(0L)
            sentBytesAll.set(0L)
            activeUploadingName = ""

            if (failed == 0) {
                binding.progressBar.progress = 100
                binding.tvStatus.text = getString(R.string.upload_done)
                Toast.makeText(this@MainActivity,
                    getString(R.string.upload_done_toast, succeeded), Toast.LENGTH_SHORT).show()
                refreshFiles()
                hideProgressLater()
            } else {
                val msg = api.lastError ?: getString(R.string.err_network)
                binding.tvStatus.text = getString(R.string.upload_partial, failed, totalQueued)
                askRetry(getString(R.string.upload_fail_msg, msg, succeeded, totalQueued)) {
                    val retryUris = failedList.toList()
                    failedList.clear()
                    chooseUploadSpace(retryUris.map { uri ->
                        UploadTask(uri, getFileName(uri) ?: "unknown", getFileSize(uri))
                    })
                }
            }
        }
    }

    // --------------------------------------------------------------------------- #
    // 删除
    // --------------------------------------------------------------------------- #
    private fun confirmDelete(f: FileItem) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete))
            .setMessage(getString(R.string.confirm_delete, f.name))
            .setPositiveButton(getString(R.string.delete)) { _, _ ->
                val api = api ?: return@setPositiveButton
                scope.launch {
                    val ok = api.deleteFile(f.name, f.space.takeIf { it.isNotEmpty() })
                    withContext(Dispatchers.Main) {
                        if (ok) {
                            Toast.makeText(this@MainActivity, getString(R.string.deleted), Toast.LENGTH_SHORT).show()
                            refreshFiles()
                        } else {
                            Toast.makeText(this@MainActivity,
                                api.lastError ?: getString(R.string.delete_fail), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    // --------------------------------------------------------------------------- #
    // 下载（应用专属目录，无需任何存储权限）
    // --------------------------------------------------------------------------- #
    private fun downloadFile(f: FileItem, destOverride: File? = null) {
        val api = api ?: return
        if (opRunning) {
            Toast.makeText(this, getString(R.string.busy), Toast.LENGTH_SHORT).show()
            return
        }
        downloadDir.mkdirs()
        // 重试时复用同一个 dest，.part 文件才能被 Range 续传；保存到当前手机分区
        val dest = destOverride ?: uniqueLocalFile(sanitizeFileName(f.name))
        val space = f.space.ifEmpty { currentSpace }

        scope.launch {
            withContext(Dispatchers.Main) {
                opRunning = true
                resetRate()
                showProgress(true)
                binding.tvStatus.text = getString(R.string.downloading_name, f.name)
            }

            val ok = api.downloadFile(f.name, dest,
                space.takeIf { it.isNotEmpty() }) { done, total ->
                updateProgress(done, total, getString(R.string.downloading_label, f.name))
            }

            withContext(Dispatchers.Main) {
                opRunning = false
                if (ok) {
                    binding.tvStatus.text = getString(R.string.download_saved, "${localSpaceLabel()}/${dest.name}")
                    binding.progressBar.progress = 100
                    Toast.makeText(this@MainActivity, getString(R.string.download_done), Toast.LENGTH_SHORT).show()
                    hideProgressLater()
                } else {
                    binding.tvStatus.text = getString(R.string.download_fail)
                    showProgress(false)
                    askRetry(api.lastError ?: getString(R.string.download_fail_msg)) {
                        downloadFile(f, dest)
                    }
                }
            }
        }
    }

    // --------------------------------------------------------------------------- #
    // 进度展示
    // --------------------------------------------------------------------------- #
    private fun resetRate() {
        lastRateAt = 0L
        lastRateDone = 0L
        lastProgressAt = 0L
    }

    private fun updateProgress(done: Long, total: Long, label: String) {
        val now = System.currentTimeMillis()
        if (now - lastProgressAt < 200 && done < total) return
        val elapsed = (now - lastRateAt) / 1000.0
        val speed = if (lastRateAt > 0 && elapsed > 0.2 && done > lastRateDone) {
            (done - lastRateDone) / elapsed
        } else {
            0.0
        }
        lastProgressAt = now
        lastRateAt = now
        lastRateDone = done
        runOnUiThread {
            val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
            binding.progressBar.progress = pct
            val sizeText = if (total > 0) {
                " · ${FileItem.formatSize(done)} / ${FileItem.formatSize(total)}"
            } else {
                " · ${FileItem.formatSize(done)}"
            }
            val speedText = if (speed > 0) {
                " · ${FileItem.formatSize(speed.toLong())}/s" +
                    if (total > 0 && done < total) {
                        getString(R.string.eta, ((total - done) / speed).toInt())
                    } else ""
            } else ""
            binding.tvStatus.text = "$label  $pct%$sizeText$speedText"
        }
    }

    private fun showProgress(show: Boolean) {
        binding.progressBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) binding.progressBar.progress = 0
        // 传输中禁用连接/扫描按钮，但上传按钮保持可用（允许继续选文件）
        val busy = show || hasActiveTransfer
        binding.btnConnect.isEnabled = !busy
        binding.btnScan.isEnabled = !busy
    }

    private fun hideProgressLater() {
        mainHandler.postDelayed({
            if (!hasActiveTransfer) showProgress(false)
        }, 1200)
    }

    private fun askRetry(message: String, retry: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_error)
            .setMessage(message)
            .setPositiveButton(R.string.retry) { _, _ -> retry() }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun uniqueLocalFile(name: String): File {
        val dir = currentDownloadDir()
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1..999) {
            candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return File(dir, "$stem-${System.currentTimeMillis()}$ext")
    }

    private fun sanitizeFileName(name: String): String {
        val invalid = Regex("""[\\/:*?"<>|\r\n\t]""")
        val clean = invalid.replace(name, "_").trim().trim('.')
        return clean.ifBlank { getString(R.string.unnamed_file) }
    }

    // --------------------------------------------------------------------------- #
    // 已下载文件管理（App 内完成删除/移动/打开/分享，无需任何存储权限）
    // --------------------------------------------------------------------------- #

    /** 待移动到公共目录的文件（SAF 结果回调用） */
    private var pendingMoveFile: File? = null

    /** SAF 另存为：把文件复制到用户自选的公共位置（系统授权，无需存储权限） */
    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val file = pendingMoveFile
        pendingMoveFile = null
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && file != null && uri != null) {
            scope.launch {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { os ->
                        file.inputStream().use { it.copyTo(os) }
                    } != null
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(R.string.export_done_title)
                            .setMessage(getString(R.string.export_done_msg))
                            .setPositiveButton(R.string.delete_copy) { _, _ ->
                                file.delete()
                                Toast.makeText(this@MainActivity, getString(R.string.deleted), Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.keep, null)
                            .show()
                    } else {
                        Toast.makeText(this@MainActivity, getString(R.string.export_fail), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showDownloadOptions() {
        val dir = currentDownloadDir()
        val files = (dir.listFiles()?.filter { it.isFile } ?: emptyList())
            .sortedByDescending { it.lastModified() }
        val title = getString(R.string.downloads_dir_title, localSpaceLabel())

        if (files.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(R.string.downloads_empty)
                .setNeutralButton(R.string.local_space_switch) { _, _ -> chooseLocalSpace() }
                .setPositiveButton(getString(R.string.close), null)
                .show()
            return
        }

        val names = files.map { "${it.name}  (${FileItem.formatSize(it.length())})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("$title (${files.size})")
            .setItems(names) { _, idx -> showFileActions(files[idx]) }
            .setPositiveButton(R.string.share_all) { _, _ -> shareAllFiles(files) }
            .setNeutralButton(R.string.local_space_switch) { _, _ -> chooseLocalSpace() }
            .setNegativeButton(getString(R.string.close), null)
            .show()
    }

    /** 切换手机分区：已下载列表按分区查看，后续下载也保存到该分区 */
    private fun chooseLocalSpace() {
        downloadDir.mkdirs()
        val subs = (downloadDir.listFiles()?.filter { it.isDirectory } ?: emptyList())
            .map { it.name }.sorted()
        val labels = mutableListOf(getString(R.string.local_space_default))
        labels.addAll(subs)
        val values = mutableListOf("")
        values.addAll(subs)
        var checked = values.indexOf(localSpace).let { if (it >= 0) it else 0 }
        AlertDialog.Builder(this)
            .setTitle(R.string.local_space_switch)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { _, which -> checked = which }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                localSpace = values[checked]
                Toast.makeText(this, getString(R.string.download_save_toast, localSpaceLabel()),
                    Toast.LENGTH_SHORT).show()
                showDownloadOptions()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 单个已下载文件的操作菜单 */
    private fun showFileActions(file: File) {
        val actions = arrayOf(getString(R.string.open), getString(R.string.share), getString(R.string.move_save), getString(R.string.delete))
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(actions) { _, idx ->
                when (idx) {
                    0 -> openFile(file)
                    1 -> shareAllFiles(listOf(file))
                    2 -> exportFile(file)
                    3 -> confirmDeleteLocal(file)
                }
            }
            .setNegativeButton(R.string.back, null)
            .show()
    }

    /** 用系统应用打开已下载文件 */
    private fun openFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, guessMime(file))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            intent.resolveActivity(packageManager)?.let { startActivity(intent) }
                ?: Toast.makeText(this, getString(R.string.no_app), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.open_fail, e.message), Toast.LENGTH_SHORT).show()
        }
    }

    /** SAF 导出到公共目录（如 Download），用户自选位置，系统授权无需权限 */
    private fun exportFile(file: File) {
        pendingMoveFile = file
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = guessMime(file)
            putExtra(Intent.EXTRA_TITLE, file.name)
        }
        try {
            exportLauncher.launch(intent)
        } catch (e: Exception) {
            pendingMoveFile = null
            Toast.makeText(this, getString(R.string.picker_fail, e.message), Toast.LENGTH_LONG).show()
        }
    }

    /** 删除 App 内的已下载文件（专属目录，无需权限） */
    private fun confirmDeleteLocal(file: File) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete))
            .setMessage(getString(R.string.confirm_delete_local, file.name))
            .setPositiveButton(getString(R.string.delete)) { _, _ ->
                if (file.delete()) {
                    Toast.makeText(this, getString(R.string.deleted), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(R.string.delete_fail), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    /** 用系统文件管理器打开下载目录 */
    private fun openDirWithFileManager() {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", downloadDir)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "resource/folder")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // 备选：ACTION_VIEW 无法打开目录时改用 ACTION_GET_CONTENT 展示文件列表
            intent.resolveActivity(packageManager)?.let {
                startActivity(intent)
            } ?: run {
                showFallbackNotice(downloadDir.absolutePath)
            }
        } catch (e: Exception) {
            showFallbackNotice(downloadDir.absolutePath)
        }
    }

    private fun showFallbackNotice(path: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.fm_unsupported_title)
            .setMessage(getString(R.string.fm_unsupported_msg, path))
            .setPositiveButton(R.string.copy_path) { _, _ -> copyPathToClipboard() }
            .setNegativeButton(getString(R.string.close), null)
            .show()
    }

    /** 用系统分享菜单一次性把所有下载文件发出去 */
    private fun shareAllFiles(files: List<File>) {
        if (files.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_downloads_toast), Toast.LENGTH_SHORT).show()
            return
        }
        val uris = files.mapNotNull { file ->
            try {
                FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            } catch (_: Exception) { null }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, getString(R.string.share_link_fail), Toast.LENGTH_SHORT).show()
            return
        }
        val mime = guessMime(files.first())
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_title)))
    }

    private fun guessMime(file: File): String {
        return when (file.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            else -> "*/*"
        }
    }

    /** 在 App 内部用 WebView 展示已下载文件列表（HTML） */
    private fun showHtmlList(files: List<File>) {
        val html = StringBuilder()
        html.append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
        html.append("h2{margin-top:0}table{border-collapse:collapse;width:100%}")
        html.append("td,th{border-bottom:1px solid #333;padding:8px;text-align:left}")
        html.append("body{font-family:sans-serif;padding:16px;background:#111;color:#eee}")
        html.append("</style></head><body><h2>" + getString(R.string.html_downloads_title, files.size) + "</h2>")
        html.append("<table><thead><tr><th>" + getString(R.string.html_col_name) + "</th><th>" + getString(R.string.html_col_size) + "</th></tr></thead><tbody>")
        files.sortedByDescending { it.lastModified() }.forEach { f ->
            html.append("<tr><td>${f.name}</td><td>${FileItem.formatSize(f.length())}</td></tr>")
        }
        html.append("</tbody></table></body></html>")

        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            webViewClient = WebViewClient()
            loadDataWithBaseURL(null, html.toString(), "text/html;charset=utf-8", null, null)
        }
        AlertDialog.Builder(this)
            .setView(webView)
            .setTitle(R.string.html_title)
            .setPositiveButton(getString(R.string.close), null)
            .show()
    }

    private fun copyPathToClipboard() {
        val text = getString(R.string.path_copied_text, downloadDir.absolutePath)
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("LanTransfer", text))
        Toast.makeText(this, getString(R.string.path_copied), Toast.LENGTH_SHORT).show()
    }

    // --------------------------------------------------------------------------- #
    // SAF 文件解析工具
    // --------------------------------------------------------------------------- #
    private fun getFileName(uri: Uri): String? {
        var result: String? = null
        if (uri.scheme == "content") {
            val cursor = contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) result = it.getString(idx)
                }
            }
        }
        return result ?: uri.lastPathSegment ?: "file"
    }

    private fun getFileSize(uri: Uri): Long {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getLong(0) else -1
            } ?: contentResolver.openFileDescriptor(uri, "r")?.use {
                it.statSize
            } ?: -1
        } catch (e: Exception) { -1 }
    }

    /** 每 5 秒自动刷新一次电脑端目录；传输中跳过，避免干扰进度显示 */
    private val autoRefreshTask = object : Runnable {
        override fun run() {
            if (api != null && !hasActiveTransfer) refreshFiles()
            mainHandler.postDelayed(this, 5000)
        }
    }

    override fun onResume() {
        super.onResume()
        // 每次进入（含切回前台）都刷新一次目录，并启动定时刷新
        if (api != null) refreshFiles()
        mainHandler.removeCallbacks(autoRefreshTask)
        mainHandler.postDelayed(autoRefreshTask, 5000)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(autoRefreshTask)
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
    }
}
