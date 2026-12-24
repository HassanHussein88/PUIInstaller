package com.panl.installer.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.panl.installer.i18n.tr

/**
 * 安装 / 卸载的执行层。
 *
 * 系统安装器的身份（INSTALL_PACKAGES）让我们可以走 [PackageInstaller] 的静默路径：
 * 会话 commit 之后系统直接安装，不再弹「是否安装」二次确认。
 * 没有该权限时系统会把确认界面通过 [PackageInstaller.STATUS_PENDING_USER_ACTION] 抛回来，
 * 这里原样转交给系统处理，避免死循环。
 */
object InstallEngine {

    const val EXTRA_SESSION_ID = "com.panl.installer.extra.SESSION_ID"
    const val EXTRA_PACKAGE_NAME = "com.panl.installer.extra.PACKAGE_NAME"
    const val EXTRA_STATUS = "com.panl.installer.extra.STATUS"
    const val EXTRA_MESSAGE = "com.panl.installer.extra.MESSAGE"

    private const val TAG = "InstallEngine"

    /** 兜底的「安装途径」：来源预设为空、或列表里第一项没装时用它。 */
    const val INSTALLER_PACKAGE = "com.android.shell"

    /**
     * 这次安装登记给系统的「安装途径」：来源预设的第一项。
     *
     * 以前写死 shell，设置里把来源改成只剩 com.android.vending 也没用 ——
     * 应用详情页的「安装途径」永远还是 com.android.shell。
     */
    /**
     * 会话里登记的「安装途径」。
     *
     * 没有 INSTALL_PACKAGES 时，把别的包名（com.android.vending / com.android.shell）
     * 写进会话会被 PMS 直接拒绝：`Package com.android.vending does not belong to <uid>`
     * —— 整个 createSession 抛异常，APK 还没开始读就失败了（ColorOS 17 实测）。
     * 所以没有系统安装权限时干脆不登记来源，让会话的 installerPackageName 留空。
     */
    private fun applyInstallerPackage(
        context: Context,
        params: PackageInstaller.SessionParams,
        installerPkg: String
    ) {
        if (!PackageUtils.hasInstallPermission(context)) return
        runCatching { params.setInstallerPackageName(installerPkg) }
    }

    private fun resolveInstallerPackage(context: Context): String {
        val preferred = runCatching { Settings.get(context).preferredInstallerPackage }
            .getOrNull()
            ?.trim()
            .orEmpty()
        if (preferred.isEmpty()) return INSTALLER_PACKAGE
        // 没安装的包名登记上去只会被系统判成非法来源，直接退回 shell
        val installed = runCatching {
            context.packageManager.getPackageInfo(preferred, 0)
            true
        }.getOrDefault(false)
        return if (installed) preferred else INSTALLER_PACKAGE
    }

    /** 伪会话 id：这次安装是 root 直接装的，没有真正的 PackageInstaller 会话。 */
    const val ROOT_SESSION_ID = 0

    /** root 直接安装的结果。 */
    private sealed interface RootInstallResult {
        /** 装好了（[Bus.outcome] 已经写好）。 */
        data object Ok : RootInstallResult
        /** 没有 root / su 被拒：退回会话流程。 */
        data object NotRooted : RootInstallResult
        /** 有 root，但 pm 明确报错：把错误给用户，不要再走会话流程。 */
        data class Failed(val message: String) : RootInstallResult
    }

    /**
     * 有 root 就 `pm install`：不建会话、不弹系统确认、不需要系统安装器身份。
     *
     * 这是本 fork 的主路径 —— 他的机器上 PUI 已经在 KernelSU/BreKSU 的授权列表里，
     * 走这条路就不需要模块、不需要 INSTALL_PACKAGES，也不会再撞上「系统确认意图
     * 指回自己」的死循环。
     */
    private suspend fun installWithRoot(
        apk: File,
        splits: List<File>,
        allowDowngrade: Boolean,
        testOnly: Boolean,
        onProgress: (Float) -> Unit
    ): RootInstallResult {
        val files = buildList {
            add(apk)
            splits.forEach { add(it) }
        }
        onProgress(0.05f)
        val (ok, out) = installApksAsRoot(
            files,
            allowDowngrade = allowDowngrade,
            allowTest = testOnly,
            timeoutSec = 300
        )
        onProgress(1f)
        if (ok && out.contains("Success")) {
            Log.i(TAG, "root install ok: ${apk.name} splits=${splits.size}")
            return RootInstallResult.Ok
        }
        Log.w(TAG, "root install failed: ok=$ok out=${out.take(240)}")
        // su 本身没通（没授权 root、没有 su、命令不认识）才退回会话流程；
        // 明确的安装失败（INSTALL_FAILED_*）退回去也没用，直接把原因给用户。
        if (looksLikeNoRoot(out)) return RootInstallResult.NotRooted
        return RootInstallResult.Failed(out.ifBlank { tr("root 安装失败", "Root install failed") })
    }

    private fun looksLikeNoRoot(out: String): Boolean {
        val o = out.lowercase()
        return o.isBlank() ||
            o.contains("permission denied") ||
            o.contains("not found") ||
            o.contains("su:") ||
            o.contains("unknown command")
    }

    /** 一次安装的结果，接收器写入、界面读取。 */
    data class Outcome(
        val success: Boolean,
        val packageName: String?,
        val message: String,
        val statusCode: Int,
        /** 系统是因为「版本低于已安装版本」拒的，可以走 root 兜底。 */
        val downgradeBlocked: Boolean = false,
        /** 系统是因为 testOnly 包被拒的，可以走 root `pm install -t` 兜底。 */
        val testOnlyBlocked: Boolean = false,
        val at: Long = System.currentTimeMillis()
    )

    /** 跨「Activity ↔ BroadcastReceiver」的结果总线：同一个进程，直接状态共享即可。 */
    object Bus {
        var outcome by mutableStateOf<Outcome?>(null)
        var sessionId by mutableStateOf(-1)
    }

    /** 把 [apk] 写进一个安装会话并 commit。
     *
     * @param onProgress 0..1 的写入进度；commit 之后由接收器回调最终结果。
     * @return 会话 id；失败返回 -1，并把错误写进 [Bus.outcome]。
     */
    suspend fun install(
        context: Context,
        apk: File,
        packageName: String,
        allowDowngrade: Boolean,
        safeMode: Boolean = false,
        /** 拆分包（.apks/.xapk/.apkm）解出来的分片，空表示普通单 apk。 */
        splits: List<File> = emptyList(),
        onProgress: (Float) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val installerPkg = resolveInstallerPackage(context)
        // testOnly 测试包必须带 INSTALL_ALLOW_TEST，否则系统直接 INSTALL_FAILED_TEST_ONLY
        val testOnlyApk = isTestOnlyApk(context, apk)
        if (testOnlyApk) {
            Log.i(TAG, "testOnly apk: $packageName, INSTALL_TEST_ONLY_PACKAGE=" +
                VerificationBypass.hasTestOnlyPermission(context))
        }
        // ── 主路径：有 root 就直接 pm install，一个 PackageInstaller 会话都不建 ──
        //
        // 这条路绕开了整个「会话 → 系统确认 → 再提交」的循环，也不需要 INSTALL_PACKAGES、
        // 不需要模块接管，不关心分区是不是 EROFS / dm-verity（pm 自己走系统的安装流程），
        // 而且天生就是静默安装。root 不可用时才落回下面的会话流程。
        when (val root = installWithRoot(apk, splits, allowDowngrade, testOnlyApk, onProgress)) {
            RootInstallResult.Ok -> {
                Bus.outcome = Outcome(
                    success = true,
                    packageName = packageName,
                    message = tr("安装成功", "Installed"),
                    statusCode = 0
                )
                return@withContext ROOT_SESSION_ID
            }
            is RootInstallResult.Failed -> {
                Bus.outcome = Outcome(
                    success = false,
                    packageName = packageName,
                    message = root.message,
                    statusCode = -1
                )
                return@withContext -1
            }
            RootInstallResult.NotRooted -> Unit
        }

        var sessionId = -1
        try {
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL
            ).apply {
                setAppPackageName(packageName)
                setSize(apk.length())

                // 注册应用商店（RAS）的「一键安装」：告诉系统这次会话不需要用户操作。
                // 普通应用调用会被系统忽略 / 拒绝，包一层保护。
                runCatching {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }

                // 降级安装走 @SystemApi 的 setRequestDowngrade，公开 SDK 里没有，只能反射。
                // 被隐藏 API 策略拦下时静默跳过，最终由系统返回 INSTALL_FAILED_VERSION_DOWNGRADE。
                if (allowDowngrade) {
                    runCatching {
                        val m = javaClass.getMethod(
                            "setRequestDowngrade",
                            Boolean::class.javaPrimitiveType
                        )
                        m.invoke(this, true)
                    }
                }

                // ---- 安全模式 ----
                // 关：伪造安装者 + 测试包 + 低 targetSdk 绕过，尽量让系统把这次安装当成商店来源；
                // 开：老老实实用自己当安装者，只保留安装能力。
                // 安装途径统一记成 shell（不是我们自己的包名）：应用详情页的「安装途径」
                // 那一行读的就是这个值，记成 com.android.packageinstaller 会显得很怪。
                if (safeMode) {
                    applyInstallerPackage(context, this, installerPkg)
                    if (Build.VERSION.SDK_INT >= 33) {
                        runCatching { setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE) }
                    }
                    // 安全模式不主动加「测试包」标志；但真正是 testOnly 的包不加必被拒，
                    // 只对这类包补上，普通包维持安全模式原来的策略。
                    if (testOnlyApk) VerificationBypass.addInstallFlag(this, 0x00000004)
                } else {
                    applyInstallerPackage(context, this, installerPkg)
                    if (Build.VERSION.SDK_INT >= 33) {
                        runCatching { setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE) }
                    }
                    // INSTALL_ALLOW_TEST
                    VerificationBypass.addInstallFlag(this, 0x00000004)
                    if (Build.VERSION.SDK_INT >= 34) {
                        // INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK
                        VerificationBypass.addInstallFlag(this, 0x00080000)
                    }
                }
            }

            // 关掉本 UID 的安装校验（Play 保护 / 校验代理）；安全模式下不做这件事
            if (!safeMode) VerificationBypass.disableForUid(context)

            sessionId = installer.createSession(params)
            Bus.sessionId = sessionId

            installer.openSession(sessionId).use { session ->
                // 拆分包：base 必须以 "base.apk" 的名字写进去，其余分片保留原文件名
                val payload = buildList {
                    add("base.apk" to apk)
                    splits.forEach { add(it.name to it) }
                }
                val total = payload.sumOf { it.second.length() }.coerceAtLeast(1L)
                var copied = 0L
                var lastTick = 0f

                payload.forEach { (name, file) ->
                    session.openWrite(name, 0, file.length()).use { out ->
                        file.inputStream().use { input ->
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                copied += read
                                val p = (copied.toFloat() / total).coerceIn(0f, 1f)
                                // 每 1% 才回调一次，避免高频重组
                                if (p - lastTick >= 0.01f || p >= 1f) {
                                    lastTick = p
                                    onProgress(p)
                                }
                            }
                        }
                        session.fsync(out)
                    }
                }

                val resultIntent = Intent(context, InstallResultReceiver::class.java).apply {
                    putExtra(EXTRA_SESSION_ID, sessionId)
                    putExtra(EXTRA_PACKAGE_NAME, packageName)
                }
                val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_MUTABLE
                val pending = android.app.PendingIntent.getBroadcast(
                    context, sessionId, resultIntent, flags
                )
                // 跳过「开发者验证」（Android 16+）
                if (!safeMode) VerificationBypass.addDeveloperExperiment(context, packageName)

                session.commit(pending.intentSender)
            }
            // 记下来：同一个会话再 commit 一次，在没有 INSTALL_PACKAGES 时必然又回
            // STATUS_PENDING_USER_ACTION（就是那个无限循环），接收器靠这个标记识别。
            InstallConfirmGuard.markCommitted(sessionId)
            sessionId
        } catch (t: Throwable) {
            Log.w(TAG, "install failed", t)
            Bus.outcome = Outcome(
                success = false,
                packageName = packageName,
                message = t.message ?: t.javaClass.simpleName,
                statusCode = -1
            )
            if (sessionId != -1) runCatching { installer.abandonSession(sessionId) }
            -1
        }
    }


    /** 静默卸载。需要 DELETE_PACKAGES（系统安装器身份）。 */    fun uninstall(context: Context, packageName: String) {
        try {
            val intent = Intent(context, UninstallResultReceiver::class.java).apply {
                putExtra(EXTRA_PACKAGE_NAME, packageName)
            }
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_MUTABLE
            val pending = android.app.PendingIntent.getBroadcast(
                context, packageName.hashCode(), intent, flags
            )
            context.packageManager.packageInstaller.uninstall(packageName, pending.intentSender)
        } catch (t: Throwable) {
            Log.w(TAG, "uninstall failed", t)
            UninstallBus.outcome = Outcome(
                success = false,
                packageName = packageName,
                message = t.message ?: t.javaClass.simpleName,
                statusCode = -1
            )
        }
    }

    /** testOnly 包判定：直接读 APK 的 ApplicationInfo 标志位。 */
    private fun isTestOnlyApk(context: Context, apk: File): Boolean = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.absolutePath, 0)
        }
        val flags = info?.applicationInfo?.flags ?: 0
        (flags and android.content.pm.ApplicationInfo.FLAG_TEST_ONLY) != 0
    }.onFailure { Log.w(TAG, "isTestOnlyApk failed", it) }.getOrDefault(false)

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 系统拒绝降级 / testOnly 时的兜底：用 root 直接 `pm install -r -d -t`。
     *
     * 核心破解的 checkDowngrade hook 在某些 ROM 上会被别的模块（例如 LuckyTool）
     * 的替换式 hook 顶掉，这时 `INSTALL_ALLOW_DOWNGRADE` 反而最可靠；
     * testOnly 包没有 `INSTALL_TEST_ONLY_PACKAGE` 权限时也会被系统清掉放行标志，
     * root 的 `pm install -t` 走 shell/root 分支不受该权限检查影响。
     * 支持分片：base 放最前面，和 splits 一起作为 `pm install` 的多个路径参数。
     */
    suspend fun installAsRoot(
        context: Context,
        apk: File,
        splits: List<File> = emptyList()
    ): Outcome {
        // system_server 读不了 /data/user/0/<app>/cache 和 /sdcard，先落到 /data/local/tmp
        val tmpDir = "/data/local/tmp/pui_root_install"
        // 分片用序号命名，避开原始文件名里的空格/引号，省得 shell 转义出问题
        val payload = buildList {
            add("base.apk" to apk)
            splits.forEachIndexed { i, f -> add("split_$i.apk" to f) }
        }
        val copyCmd = buildString {
            append("rm -rf ").append(tmpDir).append(" && mkdir -p ").append(tmpDir)
            payload.forEach { (name, file) ->
                append(" && cp ").append(shQuote(file.absolutePath))
                    .append(" ").append(tmpDir).append("/").append(name)
            }
            append(" && chmod 644 ").append(tmpDir).append("/*")
        }
        val (copied, copyOut) = RootShell.run(copyCmd)
        if (!copied) {
            Log.w(TAG, "installAsRoot: copy failed ${copyOut.take(120)}")
            return Outcome(false, null, copyOut.ifBlank { "copy failed" }, -1)
        }
        // -t：允许 testOnly 包；同时保留 -d（允许降级）和 -r（覆盖安装）
        val (ok, out) = installApksAsRoot(payload.map { File(tmpDir, it.first) })
        RootShell.run("rm -rf $tmpDir")
        val success = ok && out.contains("Success")
        Log.i(TAG, "installAsRoot: ok=$ok success=$success splits=${splits.size} out=${out.take(160)}")
        return Outcome(
            success = success,
            packageName = null,
            message = if (success) "Success" else out.ifBlank { "root install failed" },
            statusCode = if (success) 0 else -1
        )
    }

    /**
     * 用 root 的 `pm install` 安装 base + splits。
     *
     * `pm install-multiple` 是 adb 客户端命令，设备端的 `pm` 根本不认它
     * （Android 17 会直接返回 `Unknown command: install-multiple`）。
     * 设备端正确的分片写法是把 base 和分片依次作为 `pm install` 的路径参数。
     * 少数旧环境仍只支持旧命令时再回退试一次；两者都失败时保留有意义的真实错误。
     */
    internal suspend fun installApksAsRoot(
        apks: List<File>,
        allowDowngrade: Boolean = true,
        allowTest: Boolean = true,
        timeoutSec: Long = 0
    ): Pair<Boolean, String> {
        if (apks.isEmpty()) return false to "no APK to install"
        val paths = apks.joinToString(" ") { shQuote(it.absolutePath) }
        val flags = buildString {
            append("-r")
            if (allowDowngrade) append(" -d")
            if (allowTest) append(" -t")
        }
        val modern = RootShell.run("pm install $flags $paths", timeoutSec)
        if (apks.size == 1 || (modern.first && modern.second.contains("Success"))) return modern
        val legacy = RootShell.run("pm install-multiple $flags $paths", timeoutSec)
        if (legacy.first && legacy.second.contains("Success")) return legacy
        // Android 17 的 pm install-multiple 只会回 Unknown command，别用这行覆盖真正失败原因。
        return if (legacy.second.contains("Unknown command", ignoreCase = true)) modern else legacy
    }

    /**
     * 系统拒绝后的 ROOT 兜底。
     *
     * testOnly 拒绝总会试（`pm install -t` 走 root/shell 分支，不受签名权限限制）；
     * 降级拒绝只在核心破解已接入系统框架时试（避免没装 LSPosed 也弹 root）。
     */
    suspend fun fallbackAsRootIfNeeded(
        context: Context,
        apk: File,
        splits: List<File> = emptyList(),
        outcome: Outcome,
        corePatchActive: Boolean
    ): Outcome = withContext(Dispatchers.IO) {
        if (outcome.success) return@withContext outcome
        val tryRoot = outcome.testOnlyBlocked || (outcome.downgradeBlocked && corePatchActive)
        if (!tryRoot) return@withContext outcome
        val rootOutcome = installAsRoot(context, apk, splits)
        if (rootOutcome.success) outcome.copy(success = true, message = "Success") else outcome
    }

    object UninstallBus {
        var outcome by mutableStateOf<Outcome?>(null)
    }
}

/**
 * 安装包清理：安装成功后按设置删除源文件。
 *
 * 源的来路决定了难度，逐条试：
 *  1. `file://`：有全盘权限才删得掉；
 *  2. 文件管理器 / 下载器给的 `content://`：有的 provider 实现 delete，有的只认 SAF 的 deleteDocument；
 *  3. 聊天软件（Telegram 等）给的 `content://`：走 FileProvider，**根本不实现 delete**，
 *     文件真实位置在 `Android/data/<包名>/files/...`，连 MANAGE_EXTERNAL_STORAGE 都进不去；
 *  4. 云盘：没有本地文件，删不掉也正常。
 *
 * 第 3 种是用户报的「Telegram 装完没删安装包」。办法是把 fd 反查成真实路径
 * （FileProvider 的 fd 一定指向原始文件），再用 **已授权的 ROOT** 删 —— 这是唯一可行的手段。
 * 删不掉只影响体验，不抛异常、不影响安装结果。
 */
object SourceCleaner {

    private const val TAG = "SourceCleaner"

    suspend fun delete(context: Context, uri: Uri?, staged: File?): Boolean {
        var ok = false
        staged?.let { ok = it.delete() || ok }
        if (uri == null) return ok

        when (uri.scheme?.lowercase()) {
            "file" -> {
                val path = uri.path
                ok = deletePath(path) || ok
                if (!ok) ok = deleteViaRoot(path) || ok
            }

            "content" -> {
                // 真实路径先算出来：删成功之后 provider 里的条目就没了，再查只会拿到 null。
                // 两条都算只为日志，出问题能一眼看出卡在哪一步。
                val dataPath = resolvePath(context, uri)
                val fdPath = pathFromFd(context, uri)
                val real = dataPath ?: fdPath

                // 1. 有写权限时直接删
                ok = runCatching { context.contentResolver.delete(uri, null, null) > 0 }
                    .getOrDefault(false) || ok
                // 2. SAF 文档
                if (!ok) {
                    ok = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                        .getOrDefault(false) || ok
                }
                // 3. 真实路径直接删
                if (!ok) ok = deletePath(real) || ok
                // 4. ROOT 兜底：聊天软件的缓存在别的应用私有目录里，普通权限永远删不掉
                if (!ok) ok = deleteViaRoot(real) || ok
                // 5. real 为 null 也别放弃：按 URI 结构猜路径（文件管理器的 root/... 前缀、
                //    别的应用的 FileProvider），再用 ROOT 进去删
                if (!ok) {
                    for (guess in guessPaths(context, uri)) {
                        if (deleteViaRoot(guess)) { ok = true; break }
                    }
                }
                // 6. 最后招：在那个应用的私有目录里按「同名 + 同大小」找一遍（Telegram 这种）
                if (!ok) ok = findByRoot(context, uri) || ok
                Log.i(TAG, "content uri=$uri data=$dataPath fd=$fdPath deleted=$ok")
                if (!ok) {
                    InstallerLog.record(
                        context, "CLEAN",
                        "删除安装包失败 uri=$uri data=$dataPath fd=$fdPath"
                    )
                }
            }
        }
        // 「删不掉」的很大一部分其实是「已经没了」：用户先点过一次、或者装完自动删过，
        // 再点一次时 provider 的 delete 返回 0、File.delete() 也返回 false。
        // 以「现在还在不在」为准，别把已删除报成失败。
        if (!ok && !exists(context, uri)) {
            Log.i(TAG, "source already gone: $uri")
            return true
        }
        return ok
    }

    /** 这个安装包还在不在。file 看文件系统，content 走 provider 查一次。 */
    fun exists(context: Context, uri: Uri?): Boolean {
        if (uri == null) return false
        return when (uri.scheme?.lowercase()) {
            "file" -> uri.path?.let { File(it).exists() } ?: false
            "content" -> runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.SIZE),
                    null, null, null
                )?.use { it.moveToFirst() } ?: false
                // 查不了（provider 抛权限/异常）时按「还在」处理，别把按钮藏掉
            }.getOrDefault(true)
            else -> false
        }
    }

    private fun deletePath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val file = File(path)
        // exists() 在「别的应用的 Android/data」里恒为 false，所以这里只能当快速通道
        if (!file.exists()) return false
        return runCatching { file.delete() }.getOrDefault(false)
    }

    /**
     * 从 fd 反查真实路径 —— 专治 FileProvider。
     *
     * FileProvider 的做法是「在自己进程里打开真实文件，把 fd 递过来」，
     * 所以 `/proc/self/fd/<n>` 这个符号链接就指向原始文件。
     * 必须用 readlink 而不是 File.canonicalPath：后者要逐级 stat，
     * 遇到别的应用的 `Android/data` 会 EACCES，退化成 `/proc/self/fd/12` 这种废值。
     */
    private fun pathFromFd(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val link = "/proc/self/fd/${pfd.fd}"
            // readlink 只需要 fd 本身，不需要对目标文件有任何权限
            val real = android.system.Os.readlink(link)
            // 管道 / socket 会返回 "pipe:[123]"，不是路径
            real?.takeIf { it.startsWith("/") }
                ?.takeIf { isDeletableName(it) }
                ?.let(::normalizeMount)
        }
    }.getOrElse {
        Log.i(TAG, "fd lookup failed for $uri: ${it.javaClass.simpleName} ${it.message}")
        null
    }

    /**
     * fd 反查出来的是挂载点视角的路径（`/mnt/user/0/emulated/0/...`、`/mnt/runtime/default/...`），
     * 换成用户视角的 `/storage/emulated/0/...` —— 同一个挂载点，只是 su 和日志里看着顺眼。
     */
    private fun normalizeMount(path: String): String {
        val prefixes = listOf(
            "/mnt/user/0/emulated/0/",
            "/mnt/runtime/default/emulated/0/",
            "/mnt/runtime/read/emulated/0/",
            "/mnt/runtime/write/emulated/0/"
        )
        prefixes.firstOrNull { path.startsWith(it) }?.let {
            return "/storage/emulated/0/" + path.removePrefix(it)
        }
        return path
    }

    /** 只允许删安装包这类文件：从 provider 反查出来的路径，多一道保险。 */
    private fun isDeletableName(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val n = path.lowercase()
        return n.endsWith(".apk") || n.endsWith(".apk.1") ||
            n.endsWith(".apks") || n.endsWith(".xapk") || n.endsWith(".apkm")
    }

    /**
     * 用 ROOT 删一个真实路径。
     *
     * 只对 `.apk` 生效 —— 这条路径是从 provider 反查出来的，多加一道保险，
     * 免得哪天 provider 给个奇怪的 fd 就把别的东西删了。
     * 删除结果用 su 自己确认：应用侧 stat 不到别人的目录，`File.exists()` 会骗人。
     */
    private suspend fun deleteViaRoot(path: String?): Boolean {
        if (!isDeletableName(path)) return false
        val real = path!!
        val quoted = "'" + real.replace("'", "'\\''") + "'"
        val command = "rm -f $quoted; if [ -e $quoted ]; then echo STILL; else echo GONE; fi"
        val (code, out) = kotlinx.coroutines.withTimeoutOrNull(20_000) {
            RootShell.run(command)
        } ?: (false to "timeout")
        val gone = out.contains("GONE")
        Log.i(TAG, "root delete $path -> code=$code gone=$gone out=${out.take(120)}")
        return gone
    }

    /**
     * 按 URI 结构猜真实路径 —— `data` 和 `fd` 都拿不到时的兜底。
     *
     * 两类常见情况：
     * 1. 文件管理器（ColorOS 的 `content://com.coloros.filemanager/root/storage/emulated/0/xxx.apk`）：
     *    把 `root/`、`tree/` 这类伪前缀去掉，从 `storage`/`sdcard` 开始拼绝对路径；
     * 2. 别的应用的 FileProvider（Telegram / QQ 之类）：
     *    authority 一般就是包名加后缀，拼成 `<dataDir>/<uri 里的相对路径>`，几个常见根目录都试一遍。
     *
     * 只产出 `.apk/.apks/.xapk/.apkm` 结尾的候选（[deleteViaRoot] 里还会再校验一次）。
     */
    private fun guessPaths(context: Context, uri: Uri): List<String> {
        if (uri.scheme?.lowercase() != "content") return emptyList()
        val segs = uri.pathSegments.orEmpty()
        val out = mutableListOf<String>()

        // 1. 绝对路径直接从 URI 里截出来
        val start = segs.indexOfFirst { it == "storage" || it == "sdcard" }
        if (start >= 0) out += "/" + segs.drop(start).joinToString("/")

        // 2. 去掉 root/tree/document 这些伪段后再看
        val trimmed = segs.dropWhile { it == "root" || it == "tree" || it == "document" || it == "file" }
        if (trimmed.isNotEmpty()) out += "/" + trimmed.joinToString("/")

        // 3. 别的应用的私有目录：authority → 包名，拼 dataDir
        val authority = uri.authority.orEmpty()
        val candidates = listOf(
            authority,
            authority.removeSuffix(".provider"),
            authority.removeSuffix(".fileprovider"),
            authority.removeSuffix(".fileProvider")
        ).distinct().filter { it.contains('.') }
        for (pkg in candidates) {
            val dataDir = runCatching {
                context.packageManager.getApplicationInfo(pkg, 0).dataDir
            }.getOrNull() ?: continue
            val rel = trimmed.joinToString("/")
            if (rel.isNotBlank()) out += "$dataDir/$rel"
            // FileProvider 的根可能是 cache/files/external_cache 之一，路径里不一定带这一段
            if (rel.isNotBlank()) {
                for (root in listOf("cache", "files", "external_cache", "no_backup")) {
                    out += "$dataDir/$root/$rel"
                }
            }
        }
        return out.distinct().filter { isDeletableName(it) }
    }

    /**
     * 最后手段：在那个应用的私有目录里按「同名 + 同大小」找一个 apk 删掉。
     *
     * Telegram 这类下载到 `cache/` 里往往连原始文件名都不保留（用 hash 命名），
     * URI 里只剩个 authority。所以用 provider 提供的 DISPLAY_NAME 和 SIZE 去 `find` 匹配，
     * 只在该应用自己的 dataDir 里搜，不动别处。
     */
    private suspend fun findByRoot(context: Context, uri: Uri): Boolean {
        val authority = uri.authority.orEmpty()
        val pkgCandidates = listOf(
            authority,
            authority.removeSuffix(".provider"),
            authority.removeSuffix(".fileprovider"),
            authority.removeSuffix(".fileProvider")
        ).distinct().filter { it.contains('.') }

        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    size = c.getLong(1)
                }
            }
        }
        val fileName = name?.takeIf { isDeletableName(it) } ?: return false

        for (pkg in pkgCandidates) {
            // 内部私有目录 + 外部私有目录都要搜：Telegram 这类常把下载缓存放到
            // /sdcard/Android/data/<pkg>/... 下，只搜 /data/data 会漏
            val dirs = buildList {
                runCatching { context.packageManager.getApplicationInfo(pkg, 0).dataDir }
                    .getOrNull()?.let { add(it) }
                add("/storage/emulated/0/Android/data/$pkg")
                add("/sdcard/Android/data/$pkg")
            }.distinct()

            for (dir in dirs) {
                // 先用「同名 + 同大小」，找不到再只按名字（有的 provider 不给 SIZE）
                val hits = mutableListOf<String>()
                val q = "'" + fileName.replace("'", "'\\''") + "'"
                if (size > 0) {
                    val cmd = "find '$dir' -type f -name $q -size ${size}c 2>/dev/null | head -3"
                    val (_, out) = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                        RootShell.run(cmd)
                    } ?: (false to "")
                    hits += out.lineSequence().map { it.trim() }.filter { it.startsWith("/") && isDeletableName(it) }
                }
                for (hit in hits) {
                    Log.i(TAG, "root find hit: $hit")
                    if (deleteViaRoot(hit)) return true
                }
            }
        }
        return false
    }

    /** content:// → 真实路径。只有拿到 MANAGE_EXTERNAL_STORAGE 才尝试，否则一定失败。 */
    private fun resolvePath(context: Context, uri: Uri): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (!android.os.Environment.isExternalStorageManager()) return null
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.MediaStore.MediaColumns.DATA),
                null, null, null
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()
    }
}
