package com.panl.installer.ui.install

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.panl.installer.adb.AdbRequest
import com.panl.installer.adb.AdbStage
import com.panl.installer.adb.rejectAdb
import com.panl.installer.core.ApkInfo
import com.panl.installer.core.ApkDownloader
import com.panl.installer.core.ApkInspector
import com.panl.installer.core.ApkStaging
import com.panl.installer.core.BiometricGate
import com.panl.installer.core.BundleReader
import com.panl.installer.core.Formatters
import com.panl.installer.core.InstallEngine
import com.panl.installer.core.InstallHistory
import com.panl.installer.core.LiveInstallService
import com.panl.installer.core.InstallerLog
import com.panl.installer.core.Notifications
import com.panl.installer.core.Settings
import com.panl.installer.corepatch.CorePatchPrefs
import com.panl.installer.core.SessionInstaller
import com.panl.installer.core.SourceCleaner
import com.panl.installer.core.VersionRelation
import com.panl.installer.core.WebGate
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import com.panl.installer.i18n.tr

/** ADB cancellation must survive the finishing Activity's lifecycle scope. */
private val adbExitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** 安装页的所有状态。 */
sealed interface InstallUiState {
    data object Loading : InstallUiState
    data class Preparing(val progress: Float?) : InstallUiState

    /**
     * 从分享链接下载安装包。
     *
     * @param total 服务器没给 Content-Length 时是 -1（进度条走不确定态）
     */
    data class Downloading(
        val url: String,
        val fileName: String,
        val received: Long,
        val total: Long,
        val speedBps: Long,
        /** 链接外面有 JS 验证，正在用内置浏览器过一遍（蓝奏云 / 阿里云 ESA 这类）。 */
        val verifying: Boolean = false
    ) : InstallUiState
    data class Ready(
        val info: ApkInfo,
        /**
         * 这个 APK 自己也是一个 Zygisk 模块（根目录带 module.prop + zygisk/<abi>.so，
         * 比如 TCQT / WeKit 这类「APK 即模块」的包）。
         * 有值时确认页会让用户选：装成普通应用，还是当模块交给 root 刷。
         */
        val embeddedModule: com.panl.installer.core.ModuleInfo? = null
    ) : InstallUiState
    data class Error(
        val title: String,
        val message: String,
        /** 这个链接只能交回浏览器下载时，带上原始地址（错误页会显示「用浏览器下载」）。 */
        val openUrl: String? = null
    ) : InstallUiState
    data class Installing(val stage: String, val progress: Float?) : InstallUiState
    data class Success(
        val info: ApkInfo,
        val deleted: Boolean,
        val deleteFailed: Boolean,
        /** 失败是否因为后缀/哈希凭据无法确认；false 时按缺少写权限处理。 */
        val deleteUnsupported: Boolean = false
    ) : InstallUiState
    data class Failed(val info: ApkInfo?, val message: String) : InstallUiState

    /** 选到的是模块 zip：确认后交给 root 刷入。 */
    data class ModuleConfirm(
        val module: com.panl.installer.core.ModuleInfo,
        val rootMode: com.panl.installer.core.ModuleInstaller.RootMode,
        val flashing: Boolean = false,
        val output: String? = null,
        val failed: Boolean = false,
        /** 当前进行到第几个阶段（见 ModuleInstaller.Stage 的序号），界面画步骤条用。 */
        val stage: Int = -1,
        /** 阶段附注，比如检测到的 root 名称、模块 id。 */
        val stageNote: String? = null,
        /** 刷写过程中安装脚本的实时输出（一行一条）。 */
        val log: List<String> = emptyList(),
        /** 是否在刷入成功后，把模块包里自带的 APK 一并装上（如 LSPosed 的管理器）。 */
        val installApks: Boolean = true,
        /** 装完的汇总（成功/失败各几个），没装就是 null。 */
        val apkSummary: String? = null
    ) : InstallUiState

    /** 系统把别的应用创建的安装会话丢过来确认。 */
    data class SessionConfirm(
        val sessionId: Int,
        val packageName: String,
        val label: String,
        /** 从会话暂存目录里读到的安装包信息；读不到就是 null（会话不是我们建的时常见）。 */
        val apk: ApkInfo? = null
    ) : InstallUiState

    /**
     * 批量安装：多选文件（应用内）或多选分享（系统分享面板）过来的多个包 / 模块。
     *
     * 始终按列表顺序一个一个装 —— 系统的安装会话本来就是串行的，
     * 并行反而会互相打断广播结果。列表里每一项自己有状态（待装 / 装中 / 成功 / 失败）。
     */
    data class Batch(
        val items: List<BatchItem>,
        val phase: BatchPhase = BatchPhase.Ready,
        /** 正在准备第几项（1-based）；准备阶段用来显示「读取 2/5」。 */
        val preparing: Int = 0
    ) : InstallUiState {
        val ok: Int get() = items.count { it.status == BatchStatus.Done }
        val failed: Int get() = items.count { it.status == BatchStatus.Failed || it.status == BatchStatus.Skipped }
    }
}

enum class BatchPhase { Preparing, Ready, Running, Done }

enum class BatchStatus { Pending, Running, Done, Failed, Skipped }

enum class BatchKind { Apk, Module, Unknown }

/** 批量列表里的一项。 */
data class BatchItem(
    val uri: Uri,
    val name: String,
    val kind: BatchKind,
    val apk: ApkInfo? = null,
    val module: com.panl.installer.core.ModuleInfo? = null,
    /** 「APK 即模块」：这个包里还带着 module.prop + zygisk/，可以改成当模块刷。 */
    val embeddedModule: com.panl.installer.core.ModuleInfo? = null,
    /** 用户选了「以 Zygisk 模块方式安装」（不装应用本体）。 */
    val installAsModule: Boolean = false,
    val status: BatchStatus = BatchStatus.Pending,
    /** 失败原因 / 跳过原因，成功时为 null。 */
    val note: String? = null
)

/**
 * 安装页控制器：负责「解析 intent → 准备 APK → 安装 → 清理」这条链路。
 *
 * 之所以不塞进 Activity：这套流程要跨多个挂起点（复制、写会话、等广播），
 * 放在一起才看得清状态是怎么迁移的。
 */
class InstallController(
    private val activity: ComponentActivity,
    /**
     * 「浮窗 + 通知」样式：浮窗只负责确认，点「安装」后把活交给 [LiveInstallService]，
     * 界面立刻关掉，进度和结果都在实时通知里。
     */
    private val handOffToLive: Boolean = false,
    /** ColorOS ADB 请求：其余每一步仍走与普通安装相同的状态机。 */
    private val adbRequest: AdbRequest? = null
) {

    private val TAG = "InstallController"

    var state by mutableStateOf<InstallUiState>(InstallUiState.Loading)
        private set

    /** 安装成功后等待用户决定「是否删除安装包」。 */
    var pendingDelete by mutableStateOf(false)
        private set

    var deleteDialogVisible by mutableStateOf(false)
        private set

    private var sourceUri: Uri? = null
    private var stagedFile: File? = null
    /** 已经交给前台服务了：退出时别删缓存副本，服务还要读它。 */
    private var handedOff = false
    /** 拆分包解出来的临时目录，退出时一起删。 */
    private var bundleDir: File? = null
    private var installedInfo: ApkInfo? = null
    private var adbResolved = false

    private val settings get() = Settings.get(activity)

    fun handleIntent(intent: Intent?) {
        if (intent == null) {
            state = InstallUiState.Error(tr("没有拿到安装包", "No APK received"), tr("请从文件管理器重新选择 APK", "Pick the APK again from your file manager"))
            return
        }

        // 排查第三方（小布助手、游戏更新等）传包问题时看这一行：action / 地址 / mime /
        // 多选片段数 / 授权标志 / 本进程对每个 URI 的读权限检查结果。
        val flags = intent.flags
        val grantRead = (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
        val grantUris = (listOfNotNull(intent.data) + intent.sharedStreams()).distinct()
        val permissionChecks = if (grantUris.isEmpty()) {
            "none"
        } else {
            grantUris.take(4).joinToString("; ") { uri ->
                val state = if (uri.scheme == "content") {
                    runCatching {
                        activity.checkUriPermission(
                            uri,
                            android.os.Process.myPid(),
                            android.os.Process.myUid(),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }.getOrNull()
                } else null
                val check = when (state) {
                    PackageManager.PERMISSION_GRANTED -> "granted"
                    PackageManager.PERMISSION_DENIED -> "denied"
                    null -> "n/a"
                    else -> "code=$state"
                }
                "$uri=>$check"
            }
        }
        InstallerLog.record(
            activity, "OPEN",
            "intent action=${intent.action} data=${intent.data} type=${intent.type} " +
                "clip=${intent.clipData?.itemCount ?: 0} " +
                "flags=0x${Integer.toHexString(flags)} grantRead=$grantRead " +
                "checkUriPermission=[$permissionChecks]"
        )

        if (adbRequest != null) {
            loadAdb(adbRequest)
            return
        }

        if (intent.action == ACTION_CONFIRM_INSTALL) {
            handleConfirmSession(intent)
            return
        }

        // 系统分享带来的文件：文件管理器 → 分享 → 安装器（APK / apks / xapk / apkm / 模块 zip）。
        // 多选分享（ACTION_SEND_MULTIPLE）会一次给好几个，走批量流程。
        val shared = intent.sharedStreams()
        if (shared.size > 1) {
            startBatch(shared)
            return
        }
        shared.firstOrNull()?.let { single ->
            sourceUri = single
            InstallEngine.Bus.outcome = null
            load(single)
            return
        }

        // 浏览器「分享链接」发过来的：只有一段文本，里面是 http(s) 地址
        if (intent.action == Intent.ACTION_SEND && intent.data == null) {
            handleSharedLink(intent)
            return
        }

        val data: Uri? = intent.data
        if (data == null) {
            state = InstallUiState.Error(tr("没有拿到安装包", "No APK received"), tr("Intent 里没有文件地址", "The intent has no file URI"))
            return
        }
        sourceUri = data
        InstallEngine.Bus.outcome = null
        load(data)
    }

    /** ADB 输入只替换“安装包从哪里来”，后续确认、安装和结果页全部复用官方流程。 */
    private fun loadAdb(request: AdbRequest) {
        activity.lifecycleScope.launch {
            state = InstallUiState.Preparing(null)
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    val snapshot = AdbStage.restore(activity, request)
                    val raw = ApkInspector.inspect(activity, snapshot.base)
                        ?: error(tr("无法解析安装包", "Can't parse this APK"))
                    raw.copy(
                        sourcePackage = "com.android.shell",
                        splits = snapshot.files.drop(1),
                        selectedSplits = snapshot.files.drop(1).map { it.absolutePath }.toSet()
                    )
                }
            }
            info.onSuccess { apk ->
                installedInfo = apk
                // ADB 包来自系统暂存目录，不是用户本地文件，永远不显示删除安装包操作。
                sourceExists = false
                state = InstallUiState.Ready(apk)
                if (apk.splits.isNotEmpty()) openSplitPicker()
            }.onFailure { t ->
                val message = t.message ?: tr("无法读取 ADB 暂存的安装包", "Can't read the APK staged by ADB")
                InstallerLog.record(activity, "OPEN", "ADB load failed: $message", t)
                failAdbRequest()
                state = InstallUiState.Error(tr("无法解析安装包", "Can't parse the APK"), message)
            }
        }
    }

    private suspend fun completeAdbSuccess() {
        val request = adbRequest ?: return
        if (adbResolved) return
        adbResolved = true
        withContext(Dispatchers.IO) { AdbStage.cleanup(activity.applicationContext, request) }
    }

    /** 最终失败或取消：同时让 ColorOS 的 ADB 等待方收到失败结果并清理私有快照。 */
    private suspend fun failAdbRequest() {
        val request = adbRequest ?: return
        if (adbResolved) return
        adbResolved = true
        val pkg = installedInfo?.packageName ?: request.packageName
        withContext(Dispatchers.IO) {
            rejectAdb(activity.applicationContext, request.id, pkg)
            AdbStage.cleanup(activity.applicationContext, request)
        }
    }

    /** Claim the request before leaving the main thread so Close cannot send a second cancel. */
    private fun cancelAdbInBackground() {
        val request = adbRequest ?: return
        if (adbResolved) return
        adbResolved = true
        val pkg = installedInfo?.packageName ?: request.packageName
        val context = activity.applicationContext
        adbExitScope.launch {
            rejectAdb(context, request.id, pkg)
            AdbStage.cleanup(context, request)
        }
    }

    // ---------------- 分享链接 → 下载 → 安装 ----------------

    private var downloader: ApkDownloader? = null

    /** 下下来的缓存副本：退出时删掉（它只服务于这一次安装）。 */
    private var downloadedFile: File? = null

    private fun handleSharedLink(intent: Intent) {
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
        val url = ApkDownloader.extractUrl(text)
        if (url == null) {
            state = InstallUiState.Error(
                tr("没有找到下载链接", "No download link found"),
                tr("分享内容里没有 http(s) 地址", "The shared text has no http(s) URL")
            )
            return
        }
        startDownload(url)
    }

    /** 用户在下载页点了取消。 */
    fun cancelDownload() {
        downloader?.cancel()
    }

    /** 把链接交回浏览器（网盘直链有 JS 验证 / 防盗链时只能这样）。 */
    fun openInBrowser(url: String) {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
        activity.finish()
    }

    private fun startDownload(url: String) {
        InstallEngine.Bus.outcome = null
        val name = ApkDownloader.guessName(url)
        state = InstallUiState.Downloading(url, name, 0, -1, 0)
        val engine = ApkDownloader(activity)
        downloader = engine
        InstallerLog.record(activity, "DOWNLOAD", "开始下载 $url")
        activity.lifecycleScope.launch {
            var cookie: String? = null
            var target = url
            var result: ApkDownloader.Result = ApkDownloader.Result.Failure("下载失败")
            // 最多两轮：第一轮直连；被 JS 验证挡住时用内置浏览器过一遍，再拿它给的直链重下
            var round = 0
            while (round < 2) {
                result = withContext(Dispatchers.IO) {
                    engine.download(target, cookie) { received, total, speed ->
                        // 回调在 IO 线程：进度必须回主线程改 Compose 状态
                        activity.runOnUiThread {
                            val current = state
                            if (current is InstallUiState.Downloading && current.url == url) {
                                state = current.copy(received = received, total = total, speedBps = speed)
                            }
                        }
                    }
                }
                if (result !is ApkDownloader.Result.NeedsWeb || round == 1) break
                round++
                (state as? InstallUiState.Downloading)?.let { state = it.copy(verifying = true) }
                InstallerLog.record(activity, "DOWNLOAD", "链接需要网页验证，改用内置浏览器过验证 $url")
                val gate = WebGate.harvest(activity, target)
                cookie = gate?.cookie
                if (cookie.isNullOrBlank()) {
                    result = ApkDownloader.Result.Failure(
                        "这个链接要做网页验证，内置浏览器没能通过（可能是验证码或需要登录）"
                    )
                    break
                }
                // 网盘的直链往往是一次性的：优先用验证页自己跳出来的那个地址
                if (!gate?.downloadUrl.isNullOrBlank()) {
                    target = gate!!.downloadUrl!!
                    InstallerLog.record(activity, "DOWNLOAD", "使用验证页给出的直链 $target")
                }
                (state as? InstallUiState.Downloading)?.let {
                    state = it.copy(verifying = false, received = 0, total = -1, speedBps = 0)
                }
            }
            downloader = null
            when (result) {
                is ApkDownloader.Result.Success -> {
                    downloadedFile = result.file
                    InstallerLog.record(
                        activity, "DOWNLOAD",
                        "下载完成 ${result.file.name} (${Formatters.size(result.file.length())})"
                    )
                    safeRetryDone = false
                    // 用 file:// 走原本那条「读取安装包」的路：模块识别、拆分包解包、解析都在里面
                    val uri = Uri.fromFile(result.file)
                    sourceUri = uri
                    load(uri)
                }

                is ApkDownloader.Result.Failure -> {
                    InstallerLog.record(activity, "DOWNLOAD", "下载失败 $url: ${result.message}")
                    // 4xx 基本都是网盘的防盗链 / 一次性验证：安装器直接下不了，交回浏览器最稳
                    val friendly = if (result.message.contains("HTTP 4")) {
                        tr(
                            "这个链接有网页验证或防盗链，安装器直接下载不了",
                            "This link needs a browser check or blocks direct downloads"
                        )
                    } else {
                        result.message
                    }
                    state = InstallUiState.Error(
                        tr("下载失败", "Download failed"),
                        friendly + tr("（可以点下面的按钮用浏览器下载）", " (you can open it in a browser below)"),
                        openUrl = url
                    )
                }

                ApkDownloader.Result.Cancelled -> {
                    state = InstallUiState.Error(
                        tr("已取消下载", "Download cancelled"),
                        tr("安装包没有下载完", "The APK wasn't fully downloaded")
                    )
                }

                ApkDownloader.Result.NeedsWeb -> {
                    state = InstallUiState.Error(
                        tr("下载失败", "Download failed"),
                        tr("这个链接需要网页验证", "This link needs a browser check")
                    )
                }
            }
        }
    }

    private fun handleConfirmSession(intent: Intent) {
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (sessionId == -1) {
            state = InstallUiState.Error(tr("会话无效", "Invalid session"), tr("系统没有传入安装会话 ID", "The system didn't pass an install session ID"))
            return
        }
        val pm = activity.packageManager
        val info = runCatching { pm.packageInstaller.getSessionInfo(sessionId) }.getOrNull()
        val pkg = info?.appPackageName
            ?: intent.getStringExtra("android.content.pm.extra.PACKAGE_NAME")
        val label = runCatching {
            info?.appLabel?.toString()
        }.getOrNull() ?: pkg ?: tr("未知应用", "Unknown app")

        state = InstallUiState.SessionConfirm(
            sessionId = sessionId,
            packageName = pkg ?: tr("未知包名", "Unknown package"),
            label = label
        )
        // 会话不是本应用创建的：getSessionInfo 要么返回 null，要么字段全是空的
        // （包名只在 commit 之后才填），标题只能显示「未知应用」。
        // 暂存目录里的 APK 是能直接读的，解析一下把应用名补上。
        if (info?.appPackageName == null) {
            activity.lifecycleScope.launch {
                val apk = withContext(Dispatchers.IO) { SessionInstaller.inspect(activity, sessionId) }
                val current = state
                if (apk != null && current is InstallUiState.SessionConfirm &&
                    current.sessionId == sessionId
                ) {
                    state = current.copy(
                        packageName = apk.packageName,
                        label = apk.label,
                        apk = apk
                    )
                }
            }
        }
    }

    /** 复制到缓存目录再解析：content:// 只能顺序读一次，后面写会话还要再读。 */
    private fun load(uri: Uri) {
        activity.lifecycleScope.launch {
            state = InstallUiState.Preparing(null)
            val result = withContext(Dispatchers.IO) { stage(uri) }
            if (result !is ApkStaging.StageResult.Ok) {
                val reason = (result as ApkStaging.StageResult.Failed).reason
                InstallerLog.record(
                    activity, "OPEN", "打开失败 uri=$uri 原因=$reason",
                    (result as ApkStaging.StageResult.Failed).cause
                )
                state = InstallUiState.Error(
                    tr("读取安装包失败", "Failed to read the APK"),
                    stageReason(reason, uri)
                )
                return@launch
            }
            val file = result.file
            safeRetryDone = false
            resignRetried = false
            // 模块 zip：里面是 module.prop 而不是 APK，走模块刷入这条状态。
            // 注意要排除 .apk —— 「APK 即模块」的包根目录也有 module.prop，
            // 直接当模块处理就跳过了「装应用 / 当模块」的选择（3.7.97 第一版就是这么错的）
            var isApkFile = file.name.endsWith(".apk", true) || file.name.endsWith(".apk.1", true)
            // 没有 .apk 后缀不代表不是 APK：小布助手的更新包就是「一串哈希」命名的完整 APK，
            // 里面 assets/plugin/*.apk 还带着 6 个插件。按后缀判定会把它当成「装着 6 个 APK 的 zip」，
            // 于是主包被丢掉、插件单独装 → 全部失败（3.8.82 实测）。
            if (!isApkFile) {
                val looksLikeApk = withContext(Dispatchers.IO) {
                    com.panl.installer.core.InnerApk.isApk(file)
                }
                if (looksLikeApk) {
                    // PackageManager 解析不看后缀，但 SessionWriter 写会话时按文件名当文件名用，
                    // 复制一份带 .apk 的副本更稳妥
                    val renamed = withContext(Dispatchers.IO) {
                        runCatching {
                            val out = File(activity.cacheDir, "staged-${System.currentTimeMillis()}.apk")
                            file.copyTo(out, overwrite = true)
                            out
                        }.getOrElse { file }
                    }
                    if (renamed !== file) stagedFile = renamed
                    isApkFile = true
                }
            }
            if (settings.moduleFlashEnabled && !isApkFile) {
                val module = withContext(Dispatchers.IO) { com.panl.installer.core.ModuleInspector.inspect(file) }
                if (module != null) {
                    val mode = withContext(Dispatchers.IO) { com.panl.installer.core.ModuleInstaller.detect() }
                    state = InstallUiState.ModuleConfirm(module, mode, installApks = settings.installModuleApks)
                    return@launch
                }
            }
            // 拆分包（.apks/.xapk/.apkm）：先解包，拿 base.apk 去解析，其余分片挂在 info 上
            val bundle = withContext(Dispatchers.IO) {
                if (BundleReader.isBundle(file.name)) BundleReader.extract(activity, file) else null
            }
            bundleDir = bundle?.dir
            // 普通压缩包（不是模块、也不是 apks/xapk）：里面塞了 apk 就直接挖出来装
            var target = bundle?.base ?: file
            if (bundle == null && !isApkFile) {
                // 一次把里面所有能装的都取出来：单个照旧走确认页，多个（含 apk+apks 混搭）
                // 直接转成批量列表，别静默丢掉其它的
                val inners = withContext(Dispatchers.IO) {
                    com.panl.installer.core.InnerApk.list(activity, file)
                }
                if (inners.size >= 2) {
                    InstallerLog.record(
                        activity, "OPEN",
                        "压缩包里有 ${inners.size} 个可装项，转批量：" +
                            inners.take(10).joinToString { "${it.name}(${it.length() / 1024}KB)" }
                    )
                    inners.firstOrNull()?.parentFile?.let { batchDirs += it }
                    val items = inners.map { inspectStaged(it, it.name) }
                    state = InstallUiState.Batch(items, BatchPhase.Ready)
                    return@launch
                }
                val inner = inners.firstOrNull()
                if (inner != null) {
                    innerApk = inner
                    inner.parentFile?.let { batchDirs += it }
                    target = inner
                    InstallerLog.record(activity, "OPEN", "从压缩包取出 ${inner.name}")
                }
            }
            val info = withContext(Dispatchers.IO) { ApkInspector.inspect(activity, target) }
                ?.copy(
                    sourceLabel = resolveSourceLabel(activity),
                    sourcePackage = resolveSourcePackage(activity),
                    splits = bundle?.splits.orEmpty(),
                    // copy() 不会重算默认值，这里要显式把分片全勾上
                    selectedSplits = bundle?.splits.orEmpty().map { it.absolutePath }.toSet()
                )
            if (info == null) {
                state = InstallUiState.Error(
                    tr("无法解析安装包", "Can't parse the APK"),
                    tr("文件可能不是有效的 APK，或已损坏。", "The file may not be a valid APK, or it's corrupted.")
                )
                return@launch
            }
            installedInfo = info
            sourceExists = withContext(Dispatchers.IO) { SourceCleaner.exists(activity, uri) }
            // 「APK 即模块」：根目录有 module.prop + zygisk/ 的包（TCQT / WeKit 这类），
            // 让用户在「装应用」和「当 Zygisk 模块刷」之间选一个
            val embedded =
                if (bundle == null && settings.moduleFlashEnabled) {
                    withContext(Dispatchers.IO) { com.panl.installer.core.ModuleInspector.inspect(file) }
                } else null
            state = InstallUiState.Ready(info, embedded)
            // 「APK 即模块」直接弹出安装方式选择，别让用户以为只有装应用一条路
            if (embedded != null) hybridPickerOpen = true
            // 拆分包直接弹出组件选择：这类包默认全装往往不是用户想要的（多语言/多架构全塞进去）
            if (info.splits.isNotEmpty()) openSplitPicker()
        }
    }

    /** 只有 content:// 才需要复制；file:// 直接读原文件，**不能**当成自己的暂存副本删掉。 */
    private suspend fun stage(uri: Uri): ApkStaging.StageResult {
        val result = ApkStaging.stageEx(activity, uri)
        // 只有真复制到缓存的那份才由我们删；file:// 直接读原文件时绝不能删
        if (result is ApkStaging.StageResult.Ok && result.copied) stagedFile = result.file
        return result
    }

    /** 打不开时给一句人能听懂的原因，别甩一长串 URI。 */
    private fun stageReason(reason: ApkStaging.Reason, uri: Uri): String {
        val name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        return when (reason) {
            ApkStaging.Reason.NOT_FOUND ->
                tr(
                    "文件不在了——可能已被移动、重命名或删除。请重新选择一次。",
                    "The file is gone — it may have been moved, renamed or deleted. Pick it again."
                )
            ApkStaging.Reason.NO_PERMISSION ->
                tr(
                    "没有读取这个文件的权限：分享的应用没有把文件授权给安装器，并不是安装包损坏。请把文件保存到「下载」目录后重试，或点下面的按钮重新选择文件。",
                    "The app that shared this file didn't grant the installer access to it — the APK isn't corrupted. Save the file to Download and retry, or pick it again below."
                )
            ApkStaging.Reason.READ_ERROR ->
                tr("读取文件时出错，可能空间不足或文件已损坏。", "Failed while reading the file — out of space, or the file is corrupted.")
            ApkStaging.Reason.APK1_DISABLED ->
                tr("设置里关掉了「.apk.1 支持」，这个文件按普通文件处理。", "\".apk.1 support\" is off in settings, so this file isn't treated as an APK.")
        }.let { if (name.isBlank()) it else "$name\n$it" }
    }

    /** 错误页「重新选择文件」：换一个 uri 重新走一遍读取。 */
    fun openPicked(uri: Uri) {
        // 上一轮的暂存/解包先清掉，避免叠一堆缓存
        stagedFile?.delete()
        innerApk?.delete()
        innerApk = null
        resignedApk?.delete()
        resignedApk = null
        bundleDir?.deleteRecursively()
        stagedFile = null
        bundleDir = null
        sourceUri = uri
        InstallEngine.Bus.outcome = null
        load(uri)
    }

    /** 模块确认页里那个「一并安装自带 APK」开关。 */
    fun setInstallEmbeddedApks(enabled: Boolean) {
        val st = state as? InstallUiState.ModuleConfirm ?: return
        state = st.copy(installApks = enabled)
    }

    /**
     * 刷入当前模块：**就在当前页面**跑，安装脚本的输出实时往 [InstallUiState.ModuleConfirm.log] 里追加。
     *
     * 不要切成独立 Activity —— 那会导致 InstallActivity 被 finish，
     * 它退出时的 staging 清理会把正在被 ksud 读取的模块包删掉，
     * 脚本就报 `unzip: can't open .../xxx.zip.zip`（3.8.22 实测踩到过）。
     */
    fun flashModule() {
        val st = state as? InstallUiState.ModuleConfirm ?: return
        if (st.flashing) return
        state = st.copy(
            flashing = true,
            output = null,
            failed = false,
            stage = 0,
            log = listOf("- 开始刷写：${st.module.name.ifBlank { st.module.id }}")
        )
        // 所有模块刷写都开（有些模块的按键检测不一定能识别出来，比如 zstd 压缩的包；
        // 只在刷写的这几秒里关系统弹窗，代价可以接受）
        startKeyGuard()
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                com.panl.installer.core.ModuleInstaller.install(
                    st.module.file, st.rootMode, st.module.id,
                    onStage = { stage, note ->
                        activity.runOnUiThread {
                            (state as? InstallUiState.ModuleConfirm)?.let {
                                state = it.copy(stage = stage.ordinal, stageNote = note)
                            }
                        }
                    },
                    onLine = { line ->
                        activity.runOnUiThread {
                            (state as? InstallUiState.ModuleConfirm)?.let {
                                state = it.copy(log = appendLog(it.log, line))
                            }
                        }
                    }
                )
            }
            stopKeyGuard()
            com.panl.installer.core.InstallerLog.record(
                activity, "MODULE",
                "刷入 ${st.module.id.ifBlank { st.module.name }} -> ${if (result.ok) "成功" else "失败"}"
            )
            (state as? InstallUiState.ModuleConfirm)?.let {
                state = it.copy(
                    flashing = false,
                    output = result.output,
                    failed = !result.ok,
                    log = appendLog(
                        it.log,
                        if (result.ok) "- Done" else "- 失败：${result.output.lineSequence().firstOrNull { l -> l.contains("错误", true) || l.contains("Error", true) || l.contains("失败") }?.take(160) ?: "见上方输出"}"
                    )
                )
            }

            // 刷入成功且用户勾了「一并安装」：把包里自带的 APK 装掉
            val cur = state as? InstallUiState.ModuleConfirm
            if (result.ok && cur != null && cur.installApks && cur.module.apks.isNotEmpty()) {
                val summary = installEmbeddedApks(cur)
                (state as? InstallUiState.ModuleConfirm)?.let {
                    state = it.copy(apkSummary = summary, log = appendLog(it.log, "- $summary"))
                }
            }
        }
    }

    /**
     * 把模块包里自带的 APK 装掉（LSPosed 这类会把管理器打进包里）。
     *
     * 解包到 cache 再用和批量安装同一套会话流程装，返回一句中文汇总给界面显示。
     * 解包失败（zstd 条目）/ 解析失败 / 安装失败都记在汇总里，不抛异常。
     */
    private suspend fun installEmbeddedApks(st: InstallUiState.ModuleConfirm): String {
        val dir = java.io.File(activity.cacheDir, "module_apks").apply { mkdirs() }
        val entries = com.panl.installer.core.ZipLite.entries(st.module.file).orEmpty()
        val ok = mutableListOf<String>()
        val bad = mutableListOf<String>()

        st.module.apks.forEach { name ->
            val entry = entries.firstOrNull { it.name == name } ?: return@forEach
            val out = java.io.File(dir, java.io.File(name).name)
            if (!com.panl.installer.core.ZipLite.extract(st.module.file, entry, out)) {
                bad += out.name
                return@forEach
            }
            val info = com.panl.installer.core.ApkInspector.inspect(activity, out)
            if (info == null) {
                bad += out.name
                return@forEach
            }
            InstallEngine.Bus.outcome = null
            val sessionId = InstallEngine.install(
                context = activity,
                apk = info.file,
                packageName = info.packageName,
                allowDowngrade = true,
                safeMode = settings.safeMode,
                splits = info.pickedSplits()
            ) { }
            if (sessionId == -1) {
                bad += info.label.ifBlank { out.name }
                return@forEach
            }
            var outcome = withTimeoutOrNull(180_000) {
                snapshotFlow { InstallEngine.Bus.outcome }.filterNotNull().first()
            }
            if (outcome != null && !outcome.success) {
                outcome = InstallEngine.fallbackAsRootIfNeeded(
                    context = activity,
                    apk = info.file,
                    splits = info.pickedSplits(),
                    outcome = outcome,
                    corePatchActive = CorePatchPrefs.activeInSystem
                )
            }
            if (outcome?.success == true) ok += info.label.ifBlank { out.name }
            else bad += info.label.ifBlank { out.name }
            com.panl.installer.core.InstallerLog.record(
                activity, "MODULE",
                "模块内置 APK ${info.packageName} -> ${outcome?.success == true}"
            )
        }

        // 清掉解出来的临时文件（装完就不需要了）
        runCatching { dir.listFiles()?.forEach { it.delete() } }

        return when {
            ok.isEmpty() && bad.isEmpty() -> tr("模块内没有可安装的 APK", "No installable APK inside")
            bad.isEmpty() -> tr("已一并安装：${ok.joinToString("、")}", "Also installed: ${ok.joinToString(", ")}")
            ok.isEmpty() -> tr("内置 APK 安装失败：${bad.joinToString("、")}", "Embedded APK failed: ${bad.joinToString(", ")}")
            else -> tr(
                "已安装 ${ok.size} 个：${ok.joinToString("、")}；失败 ${bad.size} 个",
                "Installed ${ok.size}: ${ok.joinToString(", ")}; ${bad.size} failed"
            )
        }
    }

    /**
     * 系统里的签名校验是否已被破解。
     *
     * 两条来源：
     *  1. 本模块（PUI 自带的核心破解）真的在 system 作用域里跑 —— [com.panl.installer.corepatch.CorePatchPrefs.activeInSystem]；
     *  2. 装了 coderstory 的「核心破解」（com.coderstory.toolkit）—— 它同样把 PMS 的签名校验 hook 掉了，
     *     只是我们读不到它的开关，所以「装了」就当作可能生效，先按原样装，失败了再补签。
     */
    private fun signatureCheckPatched(): Boolean {
        if (com.panl.installer.corepatch.CorePatchPrefs.activeInSystem) return true
        return runCatching {
            activity.packageManager.getPackageInfo("com.coderstory.toolkit", 0) != null
        }.getOrDefault(false)
    }

    /** 系统是不是因为「包里没有证书」拒的。 */
    private fun isNoCertificates(outcome: com.panl.installer.core.InstallEngine.Outcome): Boolean {
        val m = outcome.message
        return m.contains("NO_CERTIFICATES", true) ||
            m.contains("no signatures", true) ||
            m.contains("Missing certificates", true) ||
            m.contains("没有签名", true)
    }

    /** 日志封顶：只保留最后 [MAX_LOG] 行，长脚本不至于把整列列表撑爆。 */
    private fun appendLog(old: List<String>, line: String): List<String> =
        if (old.size < MAX_LOG) old + line else old.drop(old.size - MAX_LOG + 1) + line

    /** 需要按键的模块：刷写期间持续关闭系统音量条 / 电源菜单。 */
    private fun startKeyGuard() {
        if (keyGuard != null) return
        runCatching {
            // 两个保险：应用进程被杀（kill -0 失败）或超过 10 分钟就自己退出，
            // 否则 su 循环会一直发广播关系统弹窗，耗电还扰民
            val pid = android.os.Process.myPid()
            keyGuard = ProcessBuilder(
                "su", "-c",
                "rm -f /data/local/tmp/pui_keyguard_stop; i=0; " +
                    "while [ ! -f /data/local/tmp/pui_keyguard_stop ] && [ \$i -lt 1200 ] " +
                    "&& kill -0 $pid 2>/dev/null; do " +
                    "am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1; " +
                    "sleep 0.5; i=\$((i+1)); done"
            ).redirectErrorStream(true).start()
            com.panl.installer.core.InstallerLog.record(activity, "MODULE", "已启动按键守护（屏蔽音量条/电源菜单）")
        }.onFailure {
            android.util.Log.w("ModuleFlash", "key guard failed", it)
        }
    }

    /** 刷写结束：停掉守护，音量条和电源菜单立刻恢复正常。 */
    private fun stopKeyGuard() {
        val p = keyGuard ?: return
        keyGuard = null
        activity.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                // 先落标记文件让循环自己退出，再 destroy，避免残留 su 进程一直广播
                com.panl.installer.core.RootShell.run("touch /data/local/tmp/pui_keyguard_stop")
                runCatching { p.destroy() }
            }
        }
    }

    fun startInstall() {
        val info = (state as? InstallUiState.Ready)?.info ?: return

        // 未签名 + 系统没被破解：PMS 必拒，先补个签名再往下走。
        // 但如果核心破解已经在系统框架里生效（本模块 activeInSystem，或装了 coderstory 那套），
        // 系统会直接放过无签名包 —— 这时**绝不能**补签：换了签名等于把后续更新全废掉。
        if (com.panl.installer.core.ApkResigner.needsResign(info) && !signatureCheckPatched()) {
            if (resigning) return
            resigning = true
            state = InstallUiState.Preparing(null)
            activity.lifecycleScope.launch {
                val signed = withContext(Dispatchers.IO) {
                    com.panl.installer.core.ApkResigner.resign(activity, info.file)
                }
                val reInfo = signed?.let {
                    withContext(Dispatchers.IO) { com.panl.installer.core.ApkInspector.inspect(activity, it) }
                }
                resigning = false
                if (signed == null || reInfo == null) {
                    com.panl.installer.core.InstallerLog.record(activity, "SIGN", "补签失败 ${info.file.name}")
                    state = InstallUiState.Error(
                        tr("无法安装未签名包", "Can't install an unsigned APK"),
                        tr(
                            "这个包没有签名，系统会拒绝安装；补签也失败了（包结构可能有问题）。",
                            "This APK is unsigned and the system rejects it; re-signing also failed."
                        )
                    )
                    return@launch
                }
                resignedApk = signed
                com.panl.installer.core.InstallerLog.record(activity, "SIGN", "已补签 ${info.file.name} -> ${signed.name}")
                // 用签好的这份继续：分片信息沿用原来的
                installedInfo = reInfo.copy(
                    splits = info.splits,
                    selectedSplits = info.selectedSplits
                )
                state = InstallUiState.Ready(installedInfo!!, null)
                startInstall()
            }
            return
        }

        // 包名黑名单 / SharedUID 黑名单：命中直接拒
        val uid = info.sharedUserId
        // SharedUID 是「android.uid.phone」这种字符串，整串比对（忽略大小写）
        val uidBlocked = uid != null &&
            settings.blacklistSharedUids.any { it.equals(uid, ignoreCase = true) }
        if (settings.blacklistPackages.contains(info.packageName.lowercase()) || uidBlocked) {
            InstallerLog.record(activity, "INSTALL", "黑名单拦截 ${info.packageName}")
            state = InstallUiState.Failed(
                info,
                tr(
                    "该应用在黑名单中，已拒绝安装",
                    "This app is on the blacklist — install blocked"
                )
            )
            cancelAdbInBackground()
            return
        }

        // 这条签名预检是**客户端**做的，和系统里的 hook 无关。
        // 核心破解已经接入系统框架时，校验就交给系统决定：模块里的开关状态
        // 有可能还没同步过来（远程 prefs 是异步的），在这里拦一道就会变成
        // 「开关全开却装不上」——用户报的就是这个。
        if (info.relation == VersionRelation.UPDATE &&
            info.signatureMatchesInstalled == false &&
            !CorePatchPrefs.activeInSystem
        ) {
            state = InstallUiState.Failed(
                info,
                tr(
                    "与已安装版本的签名不一致，无法覆盖安装。请先卸载旧版本。",
                    "The signature doesn't match the installed version, so it can't be installed over it. Uninstall the old version first."
                )
            )
            cancelAdbInBackground()
            return
        }

        InstallEngine.Bus.outcome = null
        activity.lifecycleScope.launch {
            // 生物识别确认：开了就在真正动手前过一次系统认证（浮窗 / 浮窗+通知都算）
            if (settings.biometricBeforeInstall) {
                state = InstallUiState.Installing(
                    tr("等待设备认证…", "Waiting for device authentication…"),
                    null
                )
                val passed = BiometricGate.authenticate(activity)
                if (!passed) {
                    InstallerLog.record(activity, "INSTALL", "生物认证未通过，安装取消 ${info.packageName}")
                    failAdbRequest()
                    state = InstallUiState.Failed(
                        info,
                        tr("认证未通过，安装已取消", "Authentication failed — install cancelled")
                    )
                    return@launch
                }
            }

            // 浮窗 + 通知：签名预检过了就直接交给前台服务，浮窗马上消失。
            // 会话创建、进度、结果通知、历史记录、删源文件都由服务负责。
            if (handOffToLive) {
                handedOff = true
                LiveInstallService.start(activity, info, sourceUri, autoStart = true, adbRequest = adbRequest)
                runCatching { activity.finish() }
                return@launch
            }

            if (settings.verifyBeforeInstall) {
                state = InstallUiState.Installing(tr("正在校验安装包", "Verifying the APK"), null)
                notifyProgress(info.label, Notifications.Stage.PREPARING, tr("正在校验安装包", "Verifying the APK"))
                val ok = withContext(Dispatchers.IO) { verify(info.file) }
                if (!ok) {
                    val message = tr("安装包结构校验失败：不是有效的 zip，或缺少 AndroidManifest.xml", "APK structure check failed: not a valid zip, or AndroidManifest.xml is missing")
                    stopProgress()
                    if (settings.showNotification) Notifications.showFailed(activity, info.label, message)
                    failAdbRequest()
                    state = InstallUiState.Failed(info, message)
                    return@launch
                }
            }

            state = InstallUiState.Installing(tr("正在写入安装会话", "Writing the install session"), 0f)
            notifyProgress(info.label, Notifications.Stage.COPYING, tr("正在写入安装会话", "Writing the install session"), 0f)
            val sessionId = InstallEngine.install(
                context = activity,
                apk = info.file,
                packageName = info.packageName,
                allowDowngrade = true,
                safeMode = settings.safeMode,
                splits = info.pickedSplits()
            ) { p ->
                state = InstallUiState.Installing(tr("正在复制安装包", "Copying the APK"), p)
                notifyProgress(info.label, Notifications.Stage.COPYING, tr("正在复制安装包", "Copying the APK"), p)
            }

            if (sessionId == -1) {
                stopProgress()
                val message = InstallEngine.Bus.outcome?.message ?: tr("创建安装会话失败", "Failed to create the install session")
                InstallerLog.record(activity, "INSTALL", "创建会话失败 ${info.packageName}: $message")
                if (settings.showNotification) Notifications.showFailed(activity, info.label, message)
                failAdbRequest()
                state = InstallUiState.Failed(info, message)
                return@launch
            }

            // commit 之后系统接管，进度不可观测（这个 ROM 只在开始时回报一次），
            // 统一交给「来回扫」的不确定进度条，避免卡在某个百分比不动
            state = InstallUiState.Installing(tr("正在安装，请稍候", "Installing, please wait"), null)
            notifyProgress(info.label, Notifications.Stage.INSTALLING, tr("正在安装，请稍候", "Installing, please wait"))

            var outcome = withTimeoutOrNull(180_000) {
                snapshotFlow { InstallEngine.Bus.outcome }.filterNotNull().first()
            }
            // 系统拒绝安装时兜底：降级（核心破解 hook 可能被别的模块顶掉）或
            // testOnly 包被清掉放行标志，都用 root 的 pm install -d/-t 再试一次。
            if (outcome != null && !outcome.success) {
                outcome = InstallEngine.fallbackAsRootIfNeeded(
                    context = activity,
                    apk = info.file,
                    splits = info.pickedSplits(),
                    outcome = outcome,
                    corePatchActive = CorePatchPrefs.activeInSystem
                )
            }
            if (outcome == null) {
                val message = tr("安装超时，系统没有返回结果", "Install timed out — the system returned no result")
                InstallerLog.record(activity, "INSTALL", "安装超时 ${info.packageName}")
                if (settings.showNotification) Notifications.showFailed(activity, info.label, message)
                failAdbRequest()
                state = InstallUiState.Failed(info, message)
                return@launch
            }
            if (!outcome.success) {
                InstallerLog.record(
                    activity, "INSTALL",
                    "安装失败 ${info.packageName} status=${outcome.statusCode} msg=${outcome.message}"
                )
                if (settings.showNotification) {
                    Notifications.showFailed(activity, info.label, outcome.message)
                }
                // 系统以「没有证书」拒了：说明这台机器没有可用的核心破解，
                // 补个签名再试一次（这一次不算失败，先不弹失败通知）
                if (!resignRetried && info.signers.isEmpty() && isNoCertificates(outcome)) {
                    resignRetried = true
                    state = InstallUiState.Installing(
                        tr("系统拒绝了无签名包，正在补签后重试", "Unsigned APK rejected — re-signing and retrying"),
                        null
                    )
                    val signed = withContext(Dispatchers.IO) {
                        com.panl.installer.core.ApkResigner.resign(activity, info.file)
                    }
                    val reInfo = signed?.let {
                        withContext(Dispatchers.IO) { com.panl.installer.core.ApkInspector.inspect(activity, it) }
                    }
                    if (signed != null && reInfo != null) {
                        resignedApk = signed
                        com.panl.installer.core.InstallerLog.record(activity, "SIGN", "系统拒绝无签名包，已补签重试 ${info.file.name}")
                        installedInfo = reInfo.copy(splits = info.splits, selectedSplits = info.selectedSplits)
                        state = InstallUiState.Ready(installedInfo!!, null)
                        startInstall()
                        return@launch
                    }
                    failAdbRequest()
                    state = InstallUiState.Failed(
                        info,
                        tr("该安装包没有签名，补签也没成功", "The APK is unsigned and re-signing failed")
                    )
                    return@launch
                }

                // 系统拦截了这次安装（ROM 的安装校验 / 开发者验证）：
                // 自动切到安全模式，去掉伪造安装者和测试包，再试一次
                if (!settings.safeMode && !safeRetryDone && isBlocked(outcome)) {
                    settings.safeMode = true
                    safeRetryDone = true
                    state = InstallUiState.Installing(
                        tr("系统拦截了安装，正在用安全模式重试", "The system blocked the install — retrying in safe mode"),
                        null
                    )
                    kotlinx.coroutines.delay(700)
                    startInstall()
                    return@launch
                }
                failAdbRequest()
                state = InstallUiState.Failed(info, outcome.message)
                return@launch
            }

            completeAdbSuccess()
            // 装成功了就留一条历史（存的是**当时这个 APK** 的信息）
            InstallHistory.record(activity, info)
            // 手里的反馈：两下短震，确认装完了（设备没马达/关了触感时静默跳过）
            com.panl.installer.core.Haptics.installSuccess(activity)
            // 结果通知：实时活动样式下是胶囊原地翻成「完成 + 打开」，
            // 标准样式下就是一条普通通知，两者都带「打开」
            if (settings.showNotification) {
                Notifications.showInstalled(activity, info.label, info.packageName)
            }
            // 安装成功后：清掉暂存文件，再按设置决定是否删除源安装包
            stagedFile?.delete()
            innerApk?.delete()
            innerApk = null
            // ADB 的输入是系统托管暂存包：不询问也不自动删除。
            val shouldDelete = adbRequest == null && settings.deleteApkAfterInstall
            if (shouldDelete && settings.confirmBeforeDelete) {
                deleteDialogVisible = true
                pendingDelete = true
                state = InstallUiState.Success(info, deleted = false, deleteFailed = false)
            } else if (shouldDelete) {
                val result = withContext(Dispatchers.IO) {
                    SourceCleaner.deleteDetailed(activity, sourceUri, info.file)
                }
                if (result.deleted) sourceExists = false
                state = InstallUiState.Success(
                    info,
                    deleted = result.deleted,
                    deleteFailed = !result.deleted,
                    deleteUnsupported = result.unsupportedType
                )
            } else {
                state = InstallUiState.Success(info, deleted = false, deleteFailed = false)
            }
        }
    }

    /** 这一轮是否已经因为被拦截自动切过安全模式，避免来回重试。 */
    private var safeRetryDone = false

    /** 系统的失败结果算不算「拦截安装」。 */
    private fun isBlocked(outcome: InstallEngine.Outcome): Boolean {
        if (outcome.statusCode == android.content.pm.PackageInstaller.STATUS_FAILURE_BLOCKED) return true
        val m = outcome.message.lowercase()
        return m.contains("blocked") || m.contains("拦截") ||
            m.contains("verification") || m.contains("developer")
    }

    /** 用户在「删除安装包」对话框里的选择。 */
    fun resolveDeleteDialog(delete: Boolean) {
        deleteDialogVisible = false
        val current = state as? InstallUiState.Success ?: return
        if (!delete) return
        deleteSource()
    }

    /** 结果页上手动删除安装包（设置里没开自动删除时用）。 */
    fun deleteSourceManually() {
        if (adbRequest != null) return
        if (state !is InstallUiState.Success) return
        deleteSource()
    }

    /** 源文件还在不在 —— 结果页据此决定要不要显示「删除安装包」。 */
    fun hasSourceFile(): Boolean = sourceExists

    /** 安装包是否还在（装完、删完之后都按真实情况更新，避免「已删还让你再删一次」）。 */
    private var sourceExists by mutableStateOf(false)

    private fun deleteSource() {
        if (adbRequest != null) return
        val current = state as? InstallUiState.Success ?: return
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                SourceCleaner.deleteDetailed(activity, sourceUri, current.info.file)
            }
            if (result.deleted) sourceExists = false
            state = current.copy(
                deleted = result.deleted,
                deleteFailed = !result.deleted,
                deleteUnsupported = result.unsupportedType
            )
        }
    }

    // ---------------- 实时活动（进度通知） ----------------

    private var lastNotifyPercent = -1
    private var lastNotifyAt = 0L

    /**
     * 更新实时活动。百分比没变就跳过；变化频繁时按 250ms 节流，
     * 避免复制阶段每 1% 都走一次 NotificationManager。
     */
    private fun notifyProgress(
        label: String,
        stage: Notifications.Stage,
        text: String,
        fraction: Float? = null
    ) {
        // 「安装结果通知」关掉时，进度通知也一起停
        if (!settings.showNotification) return
        val now = android.os.SystemClock.elapsedRealtime()
        // 复制阶段按 250ms 节流，别每 1% 都推一次
        if (fraction != null && now - lastNotifyAt < 250) return
        lastNotifyAt = now
        Notifications.showInstall(
            context = activity,
            label = label,
            stage = stage,
            fraction = fraction,
            text = text,
            promoted = Notifications.canPromote(activity)
        )
    }

    private fun stopProgress() {
        lastNotifyPercent = -1
        Notifications.cancelProgress(activity)
    }

    /**
     * 这次安装是哪个应用发起的。
     * `launchedFromPackage` 是 API 34 才有的，低版本直接不显示（宁可不显示也不猜）。
     */
    private fun resolveSourceLabel(activity: android.app.Activity): String? {
        if (android.os.Build.VERSION.SDK_INT < 34) return null
        val pkg = runCatching { activity.launchedFromPackage }.getOrNull() ?: return null
        if (pkg.isBlank() || pkg == "android" || pkg == "com.android.shell") return null
        val pm = activity.packageManager
        return runCatching {
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** 发起这次安装的应用包名，拿不到（老系统 / 系统进程）返回 null。 */
    private fun resolveSourcePackage(activity: android.app.Activity): String? {
        if (android.os.Build.VERSION.SDK_INT < 34) return null
        val pkg = runCatching { activity.launchedFromPackage }.getOrNull() ?: return null
        return pkg.takeIf { it.isNotBlank() && it != "android" }
    }

    /** 结构性校验：能不能当 zip 打开、有没有 manifest。 */
    private fun verify(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() < 1024) return@runCatching false
        java.util.zip.ZipFile(file).use { zip ->
            zip.getEntry("AndroidManifest.xml") != null
        }
    }.getOrDefault(false)

    /**
     * 系统把别的应用创建的会话交过来确认时，由这里提交。
     *
     * 两种会话要分开处理：
     *  - 自己建的：`openSession` + `commit`，结果等 [InstallResultReceiver] 的广播；
     *  - 别人建的：`openSession` 必然抛 `Caller has no access to session`（PMS 只认创建者 uid），
     *    改成直接从会话暂存目录 `pm install`（见 [SessionInstaller]）。
     */
    fun confirmSession() {
        val confirm = state as? InstallUiState.SessionConfirm ?: return
        activity.lifecycleScope.launch {
            state = InstallUiState.Installing(tr("正在安装，请稍候", "Installing, please wait"), null)
            notifyProgress(confirm.label, Notifications.Stage.INSTALLING, tr("正在安装，请稍候", "Installing, please wait"))

            // 会话里的 APK 先读出来：既给结果页用，也是「接管不了」时的安装源
            val info = confirm.apk ?: withContext(Dispatchers.IO) {
                SessionInstaller.inspect(activity, confirm.sessionId)
            }
            InstallEngine.Bus.outcome = null

            val committed = withContext(Dispatchers.IO) { commitOwnSession(confirm) }
            var outcome: InstallEngine.Outcome? = if (committed) {
                withTimeoutOrNull(180_000) {
                    snapshotFlow { InstallEngine.Bus.outcome }.filterNotNull().first()
                }
            } else {
                // 接管不了别人的会话：让 root 直接 `pm install-commit`（不需要读暂存文件，
                // 读不到暂存文件也能装成功），失败才退回「读暂存目录自己装」
                withContext(Dispatchers.IO) { SessionInstaller.install(confirm.sessionId) }
                    .also {
                        if (!it.success) {
                            InstallerLog.record(
                                activity, "SESSION",
                                "外部会话安装失败 ${confirm.sessionId}: ${it.message}"
                            )
                        }
                    }
            }

            if (outcome == null) {
                stopProgress()
                state = InstallUiState.Failed(
                    null,
                    tr("安装超时，系统没有返回结果", "Install timed out — the system returned no result")
                )
                return@launch
            }
            // 自己提交的会话也可能因为 testOnly / 降级被拒，同样走 root 兜底
            if (committed && !outcome.success && info != null) {
                outcome = InstallEngine.fallbackAsRootIfNeeded(
                    context = activity,
                    apk = info.file,
                    splits = info.pickedSplits(),
                    outcome = outcome,
                    corePatchActive = CorePatchPrefs.activeInSystem
                )
            }
            if (!outcome.success) {
                stopProgress()
                if (settings.showNotification) Notifications.showFailed(activity, confirm.label, outcome.message)
                state = InstallUiState.Failed(null, outcome.message)
                return@launch
            }

            stopProgress()
            if (settings.showNotification) {
                Notifications.showInstalled(activity, confirm.label, confirm.packageName)
            }
            // 结果页要 ApkInfo；暂存文件读不到时退一步用「已安装信息」拼一个
            val installed = info ?: withContext(Dispatchers.IO) { installedInfoOf(confirm.packageName) }
            if (installed != null) InstallHistory.record(activity, installed)
            state = if (installed != null) {
                InstallUiState.Success(installed, deleted = false, deleteFailed = false)
            } else {
                InstallUiState.Failed(
                    null,
                    tr("应用已安装，但读取不到应用信息", "The app is installed, but its info can't be read")
                )
            }
        }
    }

    /**
     * 提交「本应用创建的」安装会话。
     *
     * @return false 表示这个会话不归我们管（别的应用建的），要走暂存目录那条路。
     */
    private fun commitOwnSession(confirm: InstallUiState.SessionConfirm): Boolean {
        // 没有 INSTALL_PACKAGES 时，同一个会话第二次 commit 只会再产生一次
        // STATUS_PENDING_USER_ACTION（系统的确认意图又解析回我们自己的确认页），
        // 表现就是「一直卡在正在安装」。已经提交过的会话不再重复提交，
        // 直接走调用方下面的 root 兜底路径（SessionInstaller.install）。
        if (!com.panl.installer.core.PackageUtils.hasInstallPermission(activity) &&
            com.panl.installer.core.InstallConfirmGuard.wasCommitted(confirm.sessionId)
        ) {
            Log.i(TAG, "commitOwnSession(${confirm.sessionId}) skipped: already committed, unprivileged")
            InstallerLog.record(
                activity, "SESSION",
                "会话 ${confirm.sessionId} 已提交过，且当前没有 INSTALL_PACKAGES，不再重复提交"
            )
            return false
        }

        return runCatching {
            val installer = activity.packageManager.packageInstaller
            val session = installer.openSession(confirm.sessionId)
            val intent = Intent(activity, com.panl.installer.core.InstallResultReceiver::class.java)
                .putExtra(InstallEngine.EXTRA_SESSION_ID, confirm.sessionId)
                .putExtra(InstallEngine.EXTRA_PACKAGE_NAME, confirm.packageName)
            val pending = android.app.PendingIntent.getBroadcast(
                activity,
                confirm.sessionId,
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
            )
            session.commit(pending.intentSender)
            session.close()
            com.panl.installer.core.InstallConfirmGuard.markCommitted(confirm.sessionId)
            true
        }.getOrElse {
            Log.i(TAG, "commitOwnSession(${confirm.sessionId}) failed: ${it.javaClass.simpleName} ${it.message}")
            InstallerLog.record(
                activity, "SESSION",
                "接管会话 ${confirm.sessionId} 失败（多半是别的应用创建的）: ${it.message}", it
            )
            false
        }
    }

    /** 装完之后拿不到 APK 时，用系统里已安装的信息拼一个结果页要用的 [ApkInfo]。 */
    private fun installedInfoOf(packageName: String): ApkInfo? {
        val app = ApkInspector.readInstalled(activity, packageName) ?: return null
        return ApkInfo(
            file = File(app.apkPath.orEmpty()),
            packageName = app.packageName,
            label = app.label,
            versionName = app.versionName,
            versionCode = app.versionCode,
            minSdk = app.minSdk,
            targetSdk = app.targetSdk,
            sizeBytes = app.apkSize,
            icon = app.icon,
            permissions = emptyList(),
            signers = app.signers,
            installed = app,
            isDebuggable = false,
            isSystemApp = app.isSystem,
            installLocation = 0
        )
    }

    /** 失败后回到就绪态，让用户可以再点一次安装。 */
    fun retry() {
        if (adbRequest != null) return
        val info = installedInfo ?: return
        InstallEngine.Bus.outcome = null
        state = InstallUiState.Ready(info)
    }

    /** ADB 请求被取消后系统会话已失效，不能像本地安装包一样在失败页原地重试。 */
    fun canRetry(): Boolean = adbRequest == null

    fun openApp() {
        val info = installedInfo ?: return
        val launch = activity.packageManager.getLaunchIntentForPackage(info.packageName)
        if (launch != null) {
            runCatching { activity.startActivity(launch) }
        }
    }

    // ---------------- 批量安装 ----------------

    /** 批量流程的协程；关闭页面时取消。 */
    private var batchJob: kotlinx.coroutines.Job? = null

    /** 用户在批量装的过程中点了「停止」：当前这项装完就不再往下走。 */
    private var batchStopped = false

    /** 批量里落地到缓存的副本（退出时统一删）。 */
    private val batchStaged = mutableListOf<File>()

    /** 批量里解包出来的临时目录（退出时统一删）。 */
    private val batchDirs = mutableListOf<File>()

    /**
     * 批量入口。只有一项时退回单文件流程 —— 两者的 UI 完全不同，
     * 一项也摆个列表反而多余。
     */
    fun startBatch(uris: List<Uri>) {
        val list = uris.distinct()
        if (list.isEmpty()) {
            state = InstallUiState.Error(
                tr("没有拿到安装包", "No APK received"),
                tr("请重新选择文件", "Pick the files again")
            )
            return
        }
        if (list.size == 1) {
            sourceUri = list.first()
            InstallEngine.Bus.outcome = null
            load(list.first())
            return
        }

        batchStopped = false
        InstallEngine.Bus.outcome = null
        state = InstallUiState.Batch(emptyList(), BatchPhase.Preparing, preparing = 1)
        batchJob = activity.lifecycleScope.launch {
            val items = mutableListOf<BatchItem>()
            for ((index, uri) in list.withIndex()) {
                state = InstallUiState.Batch(items.toList(), BatchPhase.Preparing, preparing = index + 1)
                items += inspectOne(uri, index)
                state = InstallUiState.Batch(items.toList(), BatchPhase.Preparing, preparing = index + 1)
            }
            state = InstallUiState.Batch(items.toList(), BatchPhase.Ready)
        }
    }

    /** 读一个文件，判断它是安装包还是模块。读不出来就记成 Unknown，列表里标红但不影响别的。 */
    private suspend fun inspectOne(uri: Uri, index: Int): BatchItem {
        val name = activity.displayNameOf(uri) ?: uri.lastPathSegment ?: "#${index + 1}"
        val staged = withContext(Dispatchers.IO) { ApkStaging.stageEx(activity, uri) }
        val file = when (staged) {
            is ApkStaging.StageResult.Ok -> staged.file
            is ApkStaging.StageResult.Failed -> return BatchItem(
                uri, name, BatchKind.Unknown,
                note = when (staged.reason) {
                    ApkStaging.Reason.NOT_FOUND -> tr("文件不在了", "File is gone")
                    ApkStaging.Reason.NO_PERMISSION -> tr("没有读取权限", "No permission")
                    ApkStaging.Reason.APK1_DISABLED -> tr(".apk.1 支持已关闭", ".apk.1 support is off")
                    ApkStaging.Reason.READ_ERROR -> tr("无法读取文件", "Can't read the file")
                }
            )
        }
        // 只有复制到缓存的那份才由我们删
        if (staged.copied) batchStaged += file
        return inspectStaged(file, name, uri)
    }

    /**
     * 已经是本地文件的项：压缩包里解出来的、批量暂存的都走这里。
     *
     * 判定顺序和单个打开一致：模块 → 拆分包 → APK，只差「没有 uri 可回写」。
     */
    private suspend fun inspectStaged(
        file: File,
        name: String,
        uri: Uri = Uri.fromFile(file)
    ): BatchItem {
        // .apk 不算模块 zip：它可能自带 module.prop（「APK 即模块」），那就得先按 APK 解析，
        // 再让用户选装应用还是当模块刷
        // 和单个打开同一套判定：没有 .apk 后缀也可能是完整 APK（看根目录有没有 AndroidManifest.xml）
        val isApkFile = file.name.endsWith(".apk", true) || file.name.endsWith(".apk.1", true) ||
            withContext(Dispatchers.IO) { com.panl.installer.core.InnerApk.isApk(file) }
        if (settings.moduleFlashEnabled && !isApkFile) {
            val module = withContext(Dispatchers.IO) { com.panl.installer.core.ModuleInspector.inspect(file) }
            if (module != null) return BatchItem(uri, name, BatchKind.Module, module = module)
        }

        val bundle = withContext(Dispatchers.IO) {
            if (BundleReader.isBundle(file.name)) BundleReader.extract(activity, file) else null
        }
        bundle?.let { batchDirs += it.dir }
        var target = bundle?.base ?: file
        if (bundle == null && !isApkFile) {
            val inner = withContext(Dispatchers.IO) {
                com.panl.installer.core.InnerApk.extract(activity, file)
            }
            if (inner != null) {
                target = inner
                inner.parentFile?.let { batchDirs += it }
            }
        }
        val info = withContext(Dispatchers.IO) { ApkInspector.inspect(activity, target) }
            ?.copy(
                sourceLabel = resolveSourceLabel(activity),
                sourcePackage = resolveSourcePackage(activity),
                splits = bundle?.splits.orEmpty()
            )
        return if (info == null) {
            BatchItem(uri, name, BatchKind.Unknown, note = tr("不是有效的安装包", "Not a valid APK"))
        } else if (info.isSplit) {
            // 分片（split）不能单独装：manifest 里没有 <application>，PMS 会 INSTALL_FAILED_INVALID_APK。
            // 小布助手的更新包就是一堆 Qigsaw 插件分片，以前这里显示「不是有效的安装包」，误导性很强。
            val hostLabel = info.installed?.label ?: info.packageName
            BatchItem(
                uri, name, BatchKind.Unknown,
                note = tr(
                    "$hostLabel 的分片，需与主包一起安装",
                    "Split of $hostLabel — must be installed together with its base"
                )
            )
        } else {
            // 内嵌模块（拆分包不查，分片里不会带模块信息）
            val embedded =
                if (bundle == null && settings.moduleFlashEnabled) {
                    withContext(Dispatchers.IO) { com.panl.installer.core.ModuleInspector.inspect(file) }
                } else null
            BatchItem(uri, name, BatchKind.Apk, apk = info, embeddedModule = embedded)
        }
    }

    /** 开始逐项安装。 */
    fun runBatch() {
        val st = state as? InstallUiState.Batch ?: return
        if (st.phase != BatchPhase.Ready) return
        batchStopped = false
        state = st.copy(phase = BatchPhase.Running)
        batchJob = activity.lifecycleScope.launch {
            if (settings.biometricBeforeInstall) {
                val passed = BiometricGate.authenticate(activity)
                if (!passed) {
                    // 认证没过：退回可再点的确认态，什么都不装
                    state = st.copy(phase = BatchPhase.Ready)
                    return@launch
                }
            }
            val items = st.items.toMutableList()
            val rootMode = if (items.any { it.kind == BatchKind.Module }) {
                withContext(Dispatchers.IO) { com.panl.installer.core.ModuleInstaller.detect() }
            } else {
                com.panl.installer.core.ModuleInstaller.RootMode.None
            }

            for (i in items.indices) {
                if (batchStopped) break
                val item = items[i]
                if (item.kind == BatchKind.Unknown) {
                    items[i] = item.copy(status = BatchStatus.Skipped)
                    state = InstallUiState.Batch(items.toList(), BatchPhase.Running)
                    continue
                }
                items[i] = item.copy(status = BatchStatus.Running, note = null)
                state = InstallUiState.Batch(items.toList(), BatchPhase.Running)
                val (ok, note) = installOne(items[i], rootMode)
                items[i] = items[i].copy(
                    status = if (ok) BatchStatus.Done else BatchStatus.Failed,
                    note = note
                )
                state = InstallUiState.Batch(items.toList(), BatchPhase.Running)
            }

            val done = items.count { it.status == BatchStatus.Done }
            InstallerLog.record(activity, "BATCH", "批量安装结束：成功 $done / 共 ${items.size}")
            // 整批跑完给一下完成触感（哪怕有失败项，也代表这一轮结束了）
            com.panl.installer.core.Haptics.installSuccess(activity)
            state = InstallUiState.Batch(items.toList(), BatchPhase.Done)
        }
    }

    /** 批量里切换某一项的安装方式：应用 ⇄ Zygisk 模块。 */
    fun toggleBatchModuleMode(index: Int) {
        val st = state as? InstallUiState.Batch ?: return
        val items = st.items.toMutableList()
        val item = items.getOrNull(index) ?: return
        if (item.embeddedModule == null) return
        items[index] = item.copy(installAsModule = !item.installAsModule)
        state = st.copy(items = items)
    }

    // ── 「APK 即模块」的安装方式选择 ───────────────────────────────────────
    var hybridPickerOpen by mutableStateOf(false)
        private set

    /**
     * 需要音量键选择的模块，刷写期间起的「按键守护」进程。
     *
     * 它只做一件事：每 0.5 秒发一次 `CLOSE_SYSTEM_DIALOGS`，
     * 把系统音量条 / 电源菜单按掉 —— 音量键是给安装脚本用的，
     * 弹出来的音量面板会挡住日志，而且是系统级窗口，应用层没法隐藏，只能这样压掉。
     */
    private var keyGuard: Process? = null

    /** 从普通压缩包里挖出来的 APK（自己解压的，退出时要删）。 */
    private var innerApk: File? = null

    /** 未签名包补签出来的副本（cache/resigned，退出时删）。 */
    private var resignedApk: File? = null

    /** 正在补签，防止连点重复签。 */
    private var resigning = false

    /** 已经因为「没证书」补签重试过一次，避免死循环。 */
    private var resignRetried = false

    fun closeHybridPicker() {
        hybridPickerOpen = false
    }

    /** 选「作为 Zygisk 模块」：不装应用本体，直接进模块确认页交给 root 刷。 */
    fun installEmbeddedAsModule() {
        val st = state as? InstallUiState.Ready ?: return
        val module = st.embeddedModule ?: return
        hybridPickerOpen = false
        activity.lifecycleScope.launch {
            val mode = withContext(Dispatchers.IO) {
                com.panl.installer.core.ModuleInstaller.detect()
            }
            state = InstallUiState.ModuleConfirm(module, mode, installApks = settings.installModuleApks)
        }
    }

    // ── 拆分包组件选择 ────────────────────────────────────────────────────
    /** 组件选择弹窗是否打开。 */
    var splitPickerOpen by mutableStateOf(false)
        private set

    /** 这次选的是哪一份包：-1 = 单个安装（当前 Ready），>=0 = 批量列表里的第几项。 */
    private var splitPickerIndex by mutableStateOf(-1)

    /** 弹窗要展示的包信息。 */
    val splitPickerTarget: ApkInfo?
        get() {
            val st = state
            return if (splitPickerIndex >= 0 && st is InstallUiState.Batch) {
                st.items.getOrNull(splitPickerIndex)?.apk
            } else {
                (st as? InstallUiState.Ready)?.info
            }
        }

    fun openSplitPicker(batchIndex: Int = -1) {
        splitPickerIndex = batchIndex
        splitPickerOpen = true
    }

    fun closeSplitPicker() {
        splitPickerOpen = false
    }

    /** 把勾选结果写回对应位置（单个安装改 Ready，批量改列表项的 apk）。 */
    fun applySplitSelection(selected: Set<String>) {
        val st = state
        if (splitPickerIndex >= 0 && st is InstallUiState.Batch) {
            val items = st.items.toMutableList()
            val item = items.getOrNull(splitPickerIndex)
            val apk = item?.apk
            if (item != null && apk != null) {
                items[splitPickerIndex] = item.copy(apk = apk.copy(selectedSplits = selected))
                state = st.copy(items = items)
            }
        } else if (st is InstallUiState.Ready) {
            state = InstallUiState.Ready(st.info.copy(selectedSplits = selected))
        }
        closeSplitPicker()
    }

    /** 真正要写进会话的分片：按勾选过滤。 */
    private fun ApkInfo.pickedSplits(): List<java.io.File> =
        splits.filter { it.absolutePath in selectedSplits }

    /** 停止：当前这项装完就不再继续（已经开始的会话没法中途取消）。 */
    fun stopBatch() {
        batchStopped = true
    }

    private suspend fun installOne(item: BatchItem, rootMode: com.panl.installer.core.ModuleInstaller.RootMode): Pair<Boolean, String?> =
        when {
            // 「APK 即模块」且用户选了模块方式：不装本体，直接把同一个文件当模块刷
            item.installAsModule && item.embeddedModule != null -> {
                val module = item.embeddedModule
                // 批量里也可能是要按键的脚本，守护同样要开
                startKeyGuard()
                val r = withContext(Dispatchers.IO) {
                    com.panl.installer.core.ModuleInstaller.install(module.file, rootMode, module.id)
                }
                stopKeyGuard()
                InstallerLog.record(activity, "BATCH", "模块 ${module.id} -> ${r.ok}")
                r.ok to (if (r.ok) null else r.output.take(160).ifBlank { tr("刷入失败", "Flash failed") })
            }

            else -> when (item.kind) {
            BatchKind.Module -> {
                val module = item.module ?: return false to tr("模块信息丢失", "Module info lost")
                startKeyGuard()
                val r = withContext(Dispatchers.IO) {
                    com.panl.installer.core.ModuleInstaller.install(module.file, rootMode, module.id)
                }
                stopKeyGuard()
                InstallerLog.record(activity, "BATCH", "模块 ${module.id} -> ${r.ok}")
                r.ok to (if (r.ok) null else r.output.take(160).ifBlank { tr("刷入失败", "Flash failed") })
            }

            BatchKind.Apk -> installApkOf(item)

            BatchKind.Unknown -> false to item.note
            }
        }

    /** 装一个 APK：和单个流程同一套会话 + 结果等待，只是不驱动 UI 状态。 */
    private suspend fun installApkOf(item: BatchItem): Pair<Boolean, String?> {
        val info = item.apk ?: return false to tr("安装包信息丢失", "APK info lost")
        InstallEngine.Bus.outcome = null
        val sessionId = InstallEngine.install(
            context = activity,
            apk = info.file,
            packageName = info.packageName,
            allowDowngrade = true,
            safeMode = settings.safeMode,
            splits = info.pickedSplits()
        ) { }
        if (sessionId == -1) {
            val message = InstallEngine.Bus.outcome?.message ?: tr("创建安装会话失败", "Failed to create the install session")
            InstallerLog.record(activity, "BATCH", "会话失败 ${info.packageName}: $message")
            return false to message
        }
        var outcome = withTimeoutOrNull(180_000) {
            snapshotFlow { InstallEngine.Bus.outcome }.filterNotNull().first()
        }
        // 版本更低 / testOnly 被系统拒时走 root 兜底
        if (outcome != null && !outcome.success) {
            outcome = InstallEngine.fallbackAsRootIfNeeded(
                context = activity,
                apk = info.file,
                splits = info.pickedSplits(),
                outcome = outcome,
                corePatchActive = CorePatchPrefs.activeInSystem
            )
        }
        val result = outcome ?: return false to tr("安装超时", "Install timed out")
        InstallerLog.record(
            activity, "BATCH",
            "${info.packageName} -> ${result.success} ${result.message}"
        )
        return result.success to (if (result.success) null else result.message)
    }

    fun cleanupOnExit() {
        // 页面没了：按键守护要先停，不然那个 su 循环会一直广播下去
        stopKeyGuard()
        // 交给服务之后这份缓存还有用，删了服务就读不到了
        if (handedOff) return
        // 用户在官方确认/失败页关闭窗口：回传 ADB 取消，并释放私有暂存副本。
        cancelAdbInBackground()
        // 页面被关掉时别再继续下（下载循环会自己删掉半截文件）
        downloader?.cancel()
        // 批量流程还在跑的话先掐掉，否则它会在页面没了之后继续装
        batchJob?.cancel()
        stagedFile?.delete()
        innerApk?.delete()
        innerApk = null
        resignedApk?.delete()
        resignedApk = null
        bundleDir?.deleteRecursively()
        batchStaged.forEach { runCatching { it.delete() } }
        batchDirs.forEach { runCatching { it.deleteRecursively() } }
        // 下载下来的副本只服务于这一次安装
        downloadedFile?.delete()
    }

    companion object {
        const val ACTION_CONFIRM_INSTALL = "android.content.pm.action.CONFIRM_INSTALL"

        /** 刷写日志最多留多少行，长脚本不至于把内存和重组压垮。 */
        private const val MAX_LOG = 400
    }
}
