package com.panl.installer.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.graphics.drawable.toBitmap
import java.io.File

/** 已安装应用的最小快照，用于版本对比与列表展示。 */
data class InstalledApp(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    /** 系统应用是否被更新过（有可卸载的更新）。系统应用本体删不掉，只能卸更新。 */
    val hasUpdates: Boolean,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val apkPath: String?,
    val apkSize: Long,
    val targetSdk: Int,
    val minSdk: Int,
    val signers: List<SignerInfo>,
    val icon: Bitmap?,
    /** 系统记录的安装来源包名（如 com.android.vending），拿不到就是 null。 */
    val installerPackage: String? = null
)

/** 待安装 APK 的完整信息。 */
data class ApkInfo(
    val file: File,
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val sizeBytes: Long,
    val icon: Bitmap?,
    val permissions: List<String>,
    val signers: List<SignerInfo>,
    val installed: InstalledApp?,
    /**
     * 这是一个分片（split）而不是完整安装包：manifest 里没有 <application>，
     * 单独装不上，必须和主包一起。小布助手的插件包（Qigsaw）就是一堆这种。
     */
    val isSplit: Boolean = false,
    /** 分片名（manifest 的 split=），拿不到就用文件名推。 */
    val splitName: String? = null,
    val isDebuggable: Boolean,
    /** AndroidManifest 里 android:testOnly="true" 的测试包。 */
    val isTestOnly: Boolean = false,
    val isSystemApp: Boolean,
    val installLocation: Int,
    /** 欧加系（OPPO/一加/realme）OSDK 目标区间，来自 AndroidManifest 的 meta-data。 */
    val minOsdk: String? = null,
    val maxOsdk: String? = null,
    /** 是不是 LSPosed / Xposed 模块（清单里声明了 meta-data xposedmodule=true）。 */
    val isXposedModule: Boolean = false,
    /** 这次安装是谁发起的（发起应用的名字），拿不到就是 null。 */
    val sourceLabel: String? = null,
    /** 发起这次安装的应用包名（launchedFromPackage），拿不到就是 null。 */
    val sourcePackage: String? = null,
    /** native 库是否全部按 16 KB 对齐；null 表示没有 native 库。 */
    val supports16K: Boolean? = null,
    /** APK 里带的 ABI（lib/<abi>/），空表示纯 Java。 */
    val abis: List<String> = emptyList(),
    /** AndroidManifest 里的 sharedUserId（拿不到就是 null）。 */
    val sharedUserId: String? = null,
    /** 拆分包（.apks/.xapk/.apkm）解出来的分片；空表示普通单 apk。 */
    val splits: List<File> = emptyList(),
    /** 拆分包里**勾选要装**的分片（绝对路径），默认全选。base.apk 不在这个集合里，它必装。 */
    val selectedSplits: Set<String> = splits.map { it.absolutePath }.toSet()
) {
    val relation: VersionRelation
        get() {
            val old = installed ?: return VersionRelation.NEW
            if (old.packageName != packageName) return VersionRelation.NEW
            return when {
                versionCode > old.versionCode -> VersionRelation.UPDATE
                versionCode < old.versionCode -> VersionRelation.DOWNGRADE
                else -> VersionRelation.REINSTALL
            }
        }

    /** 主签名者（多签名时取第一个）。 */
    val primarySigner: SignerInfo? get() = signers.firstOrNull()

    /** 是否与已安装版本签名一致 —— 不一致时覆盖安装必然失败。 */
    val signatureMatchesInstalled: Boolean?
        get() {
            val old = installed ?: return null
            if (old.signers.isEmpty() || signers.isEmpty()) return null
            return old.signers.map { it.sha256 }.toSet() == signers.map { it.sha256 }.toSet()
        }
}

enum class VersionRelation { NEW, UPDATE, DOWNGRADE, REINSTALL }

/** meta-data 里可能是 String 也可能是数字，统一转成字符串。 */
private fun android.os.Bundle?.metaString(key: String): String? =
    runCatching { this?.get(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()

object ApkInspector {

    /** 解析一个 APK 文件（必须是本进程可读的真实路径）。 */
    fun inspect(context: Context, file: File): ApkInfo? {
        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SIGNING_CERTIFICATES or
            PackageManager.GET_META_DATA

        fun archiveInfo(flag: Int): PackageInfo? = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flag.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(file.absolutePath, flag)
        }

        // 带 GET_SIGNING_CERTIFICATES 时，**未签名**的 APK 会被 PackageManager 直接解析失败返回 null
        // （收集证书那步抛异常），于是界面误报「无法解析安装包」。
        // 这里去掉签名标志再试一次：能解析就说明包本身没问题，只是没签名。
        val pi: PackageInfo = archiveInfo(flags)
            ?: archiveInfo(PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA)
            // 分片（split）在带签名标志时 PMS 解析会失败；0 标志只做轻量解析，
            // 能拿到 packageName / splitNames，用来在列表里显示「宿主 · 分片」
            ?: archiveInfo(0)
            // PMS 连轻量解析都拒（ColorOS 17 对分片就是这样）：自己读 manifest。
            // 分片的 manifest 只有 <manifest split="...">，没有 <application>，
            // 所以下面会走 isSplit 分支，返回「宿主 · 分片」的信息而不是「不是有效的安装包」。
            ?: AxmlManifest.read(file)?.let { m ->
                val host = readInstalled(context, m.packageName)
                return ApkInfo(
                    file = file,
                    packageName = m.packageName,
                    label = listOfNotNull(host?.label ?: m.packageName, m.split).joinToString(" · "),
                    versionName = m.versionName ?: "—",
                    versionCode = m.versionCode ?: 0L,
                    minSdk = 0,
                    targetSdk = 0,
                    sizeBytes = file.length(),
                    icon = host?.let {
                        runCatching { pm.getApplicationIcon(m.packageName) }.getOrNull()?.toBitmapSafe()
                    },
                    permissions = emptyList(),
                    signers = emptyList(),
                    installed = host,
                    isDebuggable = false,
                    isSystemApp = false,
                    installLocation = 0,
                    isSplit = m.isSplit,
                    splitName = m.split
                )
            }
            ?: return null

        // 分片（split）的 manifest 里没有 <application>，applicationInfo 一定是 null。
        // 以前这里直接 return null，界面上就变成「不是有效的安装包」。
        val ai = pi.applicationInfo ?: run {
            val pkg = pi.packageName ?: return null
            val split = pi.splitNames?.firstOrNull()
                ?: file.name.removeSuffix(".apk").substringAfterLast('_')
            // 宿主应用装了的话借它的名字和图标，列表里才看得懂
            val host = readInstalled(context, pkg)
            return ApkInfo(
                file = file,
                packageName = pkg,
                label = listOfNotNull(host?.label ?: pkg, split).joinToString(" · "),
                versionName = pi.versionName ?: "—",
                versionCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong(),
                minSdk = 0,
                targetSdk = 0,
                sizeBytes = file.length(),
                icon = host?.let { runCatching { pm.getApplicationIcon(pkg) }.getOrNull()?.toBitmapSafe() },
                permissions = emptyList(),
                signers = readSigners(pi),
                installed = host,
                isDebuggable = false,
                isSystemApp = false,
                installLocation = 0,
                isSplit = true,
                splitName = split,
                supports16K = false,
                abis = emptyList()
            )
        }
        // getApplicationIcon 要靠这两个字段去找 APK 里的资源
        ai.sourceDir = file.absolutePath
        ai.publicSourceDir = file.absolutePath

        val label = runCatching { pm.getApplicationLabel(ai).toString() }
            .getOrDefault(pi.packageName ?: file.name)

        val icon = runCatching { pm.getApplicationIcon(ai) }.getOrNull()?.toBitmapSafe()

        val signers = readSigners(pi)
        val installed = readInstalled(context, pi.packageName)

        return ApkInfo(
            file = file,
            packageName = pi.packageName ?: return null,
            label = label,
            versionName = pi.versionName ?: "—",
            versionCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong(),
            minSdk = if (Build.VERSION.SDK_INT >= 24) ai.minSdkVersion else 0,
            targetSdk = ai.targetSdkVersion,
            sizeBytes = file.length(),
            icon = icon,
            permissions = pi.requestedPermissions?.toList().orEmpty(),
            signers = signers,
            installed = installed,
            isDebuggable = (ai.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
            isTestOnly = (ai.flags and ApplicationInfo.FLAG_TEST_ONLY) != 0,
            isSystemApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
            installLocation = pi.installLocation,
            isXposedModule = ai.metaData
                ?.get("xposedmodule")
                ?.toString()
                ?.equals("true", ignoreCase = true) == true,
            minOsdk = ai.metaData.metaString("minOsdkVersion"),
            maxOsdk = ai.metaData.metaString("maxOsdkVersion"),
            supports16K = PageSizeCheck.detect(file),
            abis = ApkAbi.detect(file),
            sharedUserId = runCatching { pi.sharedUserId }.getOrNull()
        )
    }

    /** 只读签名（签名检测页用，不解析图标等重资源）。 */
    fun inspectSignatures(context: Context, file: File): ApkInfo? = inspect(context, file)

    fun readInstalled(context: Context, packageName: String): InstalledApp? {
        val pm = context.packageManager
        val pi = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(
                        (PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA).toLong()
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        }.getOrNull() ?: return null

        // 分片（split）的 manifest 里没有 <application>，applicationInfo 一定是 null。
        // 以前这里直接 return null，界面上就变成「不是有效的安装包」。
        val ai = pi.applicationInfo ?: return null
        val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(packageName)
        val icon = runCatching { pm.getApplicationIcon(ai) }.getOrNull()?.toBitmapSafe()
        val apkPath = ai.sourceDir
        val size = apkPath?.let { runCatching { File(it).length() }.getOrDefault(0L) } ?: 0L

        val systemApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        // 更新过的系统应用：要么带 FLAG_UPDATED_SYSTEM_APP，要么 APK 已经落到 /data 里
        val updated = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
            (systemApp && apkPath.startsWith("/data/"))

        return InstalledApp(
            packageName = packageName,
            label = label,
            versionName = pi.versionName ?: "—",
            versionCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong(),
            isSystem = systemApp,
            hasUpdates = updated,
            firstInstallTime = pi.firstInstallTime,
            lastUpdateTime = pi.lastUpdateTime,
            apkPath = apkPath,
            apkSize = size,
            targetSdk = ai.targetSdkVersion,
            minSdk = if (Build.VERSION.SDK_INT >= 24) ai.minSdkVersion else 0,
            signers = readSigners(pi),
            icon = icon,
            installerPackage = runCatching {
                pm.getInstallSourceInfo(packageName).installingPackageName
            }.getOrNull()
        )
    }

    private fun readSigners(pi: PackageInfo): List<SignerInfo> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            pi.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            pi.signatures
        } ?: return emptyList()
        return signatures.mapNotNull { ApkSignature.fromBytes(it.toByteArray()) }
    }
}

internal fun Drawable.toBitmapSafe(size: Int = 192): Bitmap? = runCatching {
    toBitmap(size, size, Bitmap.Config.ARGB_8888)
}.getOrNull()

/** 把一个 APK 的 versionName / versionCode 拼成界面上的单行文本。 */
fun ApkInfo.versionText(): String = "$versionName ($versionCode)"

fun InstalledApp.versionText(): String = "$versionName ($versionCode)"
