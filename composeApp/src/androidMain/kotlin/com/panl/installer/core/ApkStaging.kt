package com.panl.installer.core

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * 把外部 Uri 落到应用缓存里。
 *
 * 两个原因必须落地：
 *  1. `PackageManager.getPackageArchiveInfo` 只吃文件路径；
 *  2. 写安装会话需要把整包读一遍，content:// 不保证能重复打开。
 */
object ApkStaging {

    fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    /**
     * QQ / 微信 的「.apk.1」。
     *
     * 关掉开关时直接当非法文件；开着就按普通 APK 走，落到缓存时顺手把名字改回 `.apk`
     * （下游有按 `.apk` 结尾判断的地方，比如删源文件的路径检查）。
     */
    private fun isApk1(name: String?): Boolean =
        name != null && name.endsWith(".apk.1", ignoreCase = true)

    private fun copyInto(src: File, dir: File, name: String): File? = runCatching {
        val target = File(dir, name)
        src.inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output, 512 * 1024) }
        }
        target
    }.getOrNull()

    /** 暂存结果。带上失败原因，界面才能说清楚「为什么打不开」。 */
    sealed interface StageResult {
        /** @param copied 是否复制到了缓存（复制过的退出时要删，原文件不能删）。 */
        data class Ok(val file: File, val copied: Boolean) : StageResult
        data class Failed(val reason: Reason, val cause: Throwable? = null) : StageResult
    }

    enum class Reason {
        /** 路径上根本没有这个文件（被移动 / 重命名 / 删除）。 */
        NOT_FOUND,

        /** 文件在，但读不了（权限不足）。 */
        NO_PERMISSION,

        /** 读的过程中出错（空间不足、provider 异常之类）。 */
        READ_ERROR,

        /** 后缀是 .apk.1，但设置里关掉了。 */
        APK1_DISABLED
    }

    /** @return 可直接读取的 APK 文件；失败返回 null。 */
    suspend fun stage(context: Context, uri: Uri, dirName: String = "staging"): File? =
        (stageEx(context, uri, dirName) as? StageResult.Ok)?.file

    suspend fun stageEx(context: Context, uri: Uri, dirName: String = "staging"): StageResult {
        val dir = File(context.cacheDir, dirName).apply { mkdirs() }
        // 清掉超过 6 小时的残留，避免缓存目录越堆越大
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > 6 * 3600_000) it.delete() }

        if (uri.scheme == "file") {
            val path = uri.path ?: return StageResult.Failed(Reason.NOT_FOUND)
            val file = File(path)
            if (!file.exists()) return StageResult.Failed(Reason.NOT_FOUND)
            if (isApk1(file.name)) {
                if (!Settings.get(context).apk1Support) return StageResult.Failed(Reason.APK1_DISABLED)
                // 复制一份改成 .apk 的名字，别动用户原文件
                val copy = copyInto(file, dir, file.name.dropLast(2))
                    ?: return StageResult.Failed(Reason.READ_ERROR)
                return StageResult.Ok(copy, copied = true)
            }
            if (file.canRead()) return StageResult.Ok(file, copied = false)
            // canRead() 在个别 FUSE 场景会误判：直接读一次，能读就复制一份来用
            val copy = copyInto(file, dir, file.name)
                ?: return StageResult.Failed(Reason.NO_PERMISSION)
            return StageResult.Ok(copy, copied = true)
        }

        // provider 没授权时连 DISPLAY_NAME 都可能查不到；这时从 URI 还原出的
        // 本地路径文件名仍然可靠，用它判断 .apk.1 支持开关和暂存名。
        val directFile = directPathFromContentUri(uri)
        var name = displayName(context, uri)
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: directFile?.name
            ?: "package.apk"
        if (isApk1(name)) {
            if (!Settings.get(context).apk1Support) return StageResult.Failed(Reason.APK1_DISABLED)
            name = name.dropLast(2)
        }
        val target = File(dir, name)
        val failure = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output, 512 * 1024) }
            } ?: return StageResult.Failed(Reason.NO_PERMISSION)
            return StageResult.Ok(target, copied = true)
        } catch (e: CancellationException) {
            target.delete()
            throw e
        } catch (e: Throwable) {
            target.delete()
            e
        }

        // 分享方没把临时读权限交给安装器时（QQ 等应用的 FileProvider 很常见），
        // 普通 openInputStream 会被系统直接拒绝。QQ 与系统「外部存储」的 URI
        // 其实带着真实文件路径，安装器又有共享存储的读取权限，可以改读同一份
        // 本地文件；这既不需要 root，也不改变文件名里的 .apk.1 处理。
        if (isPermissionFailure(failure)) {
            directFile?.let { direct ->
                copyInto(direct, dir, name)?.let { copied ->
                    InstallerLog.record(
                        context, "OPEN",
                        "共享流读取失败，已改读本地文件 $direct（${failureSummary(failure)}）"
                    )
                    return StageResult.Ok(copied, copied = true)
                }
            }
        }

        // 真正位于其他应用私有目录（如 QQ 的 Android/data/.../cache/share）里的共享文件
        // 无法直接读。有 root 时由 root 通过原 URI 读取，避免绕过 provider 自己解析路径。
        // 只对明确作为文件分享入口的 provider + 安装包/压缩包启用，不能拿 root 去读任意
        // provider 的无授权内容。用户拒绝授权或没有 root 时继续返回失败，不会卡住。
        if (isPermissionFailure(failure)) {
            if (canUseRootFallback(context, uri)) {
                target.delete()
                if (copyContentUriAsRoot(uri, target)) {
                    InstallerLog.record(
                        context, "OPEN",
                        "共享流无读取权限，已用 root 读取并暂存到 ${target.name}（${failureSummary(failure)}）"
                    )
                    return StageResult.Ok(target, copied = true)
                }
                target.delete()
                InstallerLog.record(
                    context, "OPEN",
                    "root 兜底读取失败：${providerSummary(context, uri)}（${failureSummary(failure)}）"
                )
            } else {
                InstallerLog.record(
                    context, "OPEN",
                    "root 兜底未启用：provider 不具备文件分享标识或文件名不是安装包/压缩包" +
                        "（${providerSummary(context, uri)}）"
                )
            }
        }
        return StageResult.Failed(if (isPermissionFailure(failure)) Reason.NO_PERMISSION else Reason.READ_ERROR, failure)
    }

    /** 判断异常链里是否明确是跨应用读取权限问题，而不是磁盘/损坏错误。 */
    private fun isPermissionFailure(error: Throwable?): Boolean {
        var current = error
        var depth = 0
        while (current != null && depth++ < 8) {
            if (current is SecurityException) return true
            val message = current.message?.lowercase().orEmpty()
            if (
                "permission denial" in message || "permission denied" in message ||
                "eacces" in message || "not exported" in message ||
                "requires the provider" in message || "granturipermission" in message
            ) return true
            current = current.cause
        }
        return false
    }

    private fun failureSummary(error: Throwable): String {
        val message = error.message?.replace(Regex("\\s+"), " ")?.take(240)
        return error.javaClass.simpleName + if (message.isNullOrBlank()) "" else ": $message"
    }

    private val ROOT_FALLBACK_SUFFIXES = listOf(".apk", ".apk.1", ".apks", ".xapk", ".apkm", ".zip")

    /**
     * root 兜底只处理「文件分享型 provider + 安装包/压缩包文件名」：
     * provider 类名或 authority 含 `fileprovider`（大小写不敏感）说明它本来就在向外分享文件，
     * 只是分享方没把本次读权限交过来；有些 SDK（如王者荣耀的 ApolloFileprovider）类名是自定义
     * Provider，但 authority 仍保留了文件分享语义，所以两处都要看。
     * 后者确保不会借 root 读取与安装无关的任意私有内容。
     */
    private fun canUseRootFallback(context: Context, uri: Uri): Boolean {
        val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return false
        val provider = runCatching {
            context.packageManager.resolveContentProvider(authority, 0)
        }.getOrNull() ?: return false
        val providerSimpleName = provider.name.orEmpty().substringAfterLast('.')
        val looksLikeFileProvider =
            providerSimpleName.contains("fileprovider", ignoreCase = true) ||
                authority.contains("fileprovider", ignoreCase = true)
        if (!looksLikeFileProvider) return false
        val name = uri.lastPathSegment?.lowercase().orEmpty()
        return ROOT_FALLBACK_SUFFIXES.any { name.endsWith(it) }
    }

    /** 权限失败时写进 installer.log 的 provider 诊断，不包含文件内容。 */
    private fun providerSummary(context: Context, uri: Uri): String {
        val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return "authority=null"
        val provider = runCatching {
            context.packageManager.resolveContentProvider(authority, 0)
        }.getOrNull()
        return "authority=$authority provider=${provider?.name ?: "?"} " +
            "exported=${provider?.exported} grantUriPermissions=${provider?.grantUriPermissions} " +
            "readPermission=${provider?.readPermission ?: "-"}"
    }

    /**
     * 从已知带有真实路径的 content:// 还原本地文件。
     *
     * 只允许共享存储里的文件，并明确排除 Android/data、Android/obb：
     * 私有目录仍必须走 provider/root，不能因为 URI 可伪造而读到别处。
     */
    private fun directPathFromContentUri(uri: Uri): File? {
        if (uri.scheme != "content") return null
        val segments = uri.pathSegments ?: return null
        if (uri.authority == "com.android.externalstorage.documents") {
            val index = segments.indexOf("document")
            if (index < 0) return null
            val docId = segments.getOrNull(index + 1) ?: return null
            val colon = docId.indexOf(':')
            if (colon <= 0) return null
            val volume = docId.substring(0, colon)
            if (!Regex("[A-Za-z0-9_-]+").matches(volume)) return null
            val root = if (volume.equals("primary", true)) {
                Environment.getExternalStorageDirectory()
            } else {
                File("/storage", volume)
            }
            val relative = docId.substring(colon + 1)
            return safeSharedFile(root, relative)
        }
        // QQ / 部分微信版本：/external_files/storage/emulated/0/...；
        // FileProvider 配置的 root 是 "/"，URI 里的路径就是共享存储真实路径。
        if (segments.size > 2 && segments[0] == "external_files" && segments[1] == "storage") {
            return safeSharedFile(File("/"), segments.drop(1).joinToString("/"))
        }
        return null
    }

    private fun safeSharedFile(root: File, relative: String): File? {
        if (relative.isBlank()) return null
        val file = runCatching { File(root, relative).canonicalFile }.getOrNull() ?: return null
        val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return null
        if (!file.path.startsWith(rootPath.trimEnd('/') + "/")) return null
        if (!file.path.startsWith("/storage/")) return null
        val parts = file.path.split('/')
        // Android/data 与 Android/obb 是其他应用的私有外部目录，即使安装器
        // 持有「所有文件访问权限」也不应绕过 provider 去读。
        if (parts.zipWithNext().any { (a, b) -> a == "Android" && (b == "data" || b == "obb") }) return null
        return file.takeIf { it.isFile }
    }

    /** 单引号包裹，确保来自不可信 intent 的 URI 不能给 root shell 注入命令。 */
    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * 私有 FileProvider 目录里的文件，没有 URI 授权时只能让 root 通过原 URI 读取。
     * RootShell 使用现有 `su -c`（与刷模块同一套 root 能力）；没有 root / 被拒绝时
     * 很快返回 false。先让应用自己创建目标文件，保证写完后属主仍是安装器、可正常读取。
     */
    private suspend fun copyContentUriAsRoot(uri: Uri, target: File): Boolean {
        target.delete()
        val created = runCatching { target.createNewFile() }.getOrDefault(false)
        if (!created) return false
        val command = "content read --uri ${shellQuote(uri.toString())} > ${shellQuote(target.absolutePath)}"
        // 安装包可能很大（例如游戏整包更新），给慢设备留出足够复制时间；
        // 超时仍会中止，不会无限等待。
        val (ok, _) = RootShell.run(command, timeoutSec = 120)
        // content 命令失败时也可能返回 0（错误打在输出里），所以以目标文件是否真的有字节为准。
        if (!ok || target.length() <= 0L) {
            target.delete()
            return false
        }
        return true
    }
}
