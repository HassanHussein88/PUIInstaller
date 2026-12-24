package com.panl.installer.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import com.panl.installer.i18n.tr
import kotlinx.coroutines.runBlocking

/** 安装会话的最终状态回调。 */
class InstallResultReceiver : BroadcastReceiver() {

    private companion object {
        const val TAG = "InstallResultReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val packageName = intent.getStringExtra(InstallEngine.EXTRA_PACKAGE_NAME)
        val sessionId = intent.getIntExtra(InstallEngine.EXTRA_SESSION_ID, -1)

        // 没有系统安装权限时，系统会把「确认安装」的界面抛回来，转交即可 —— 但转交之前
        // 必须先判断这个确认界面是不是就是我们自己，否则会无限循环（见 handlePendingUserAction）。
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            handlePendingUserAction(context, confirm, sessionId, packageName)
            return
        }

        // 会话已经有最终结果，不再需要「已提交」标记
        InstallConfirmGuard.forget(sessionId)

        val success = status == PackageInstaller.STATUS_SUCCESS
        val message = if (success) tr("安装成功", "Installed") else friendlyError(status, rawMessage)

        InstallEngine.Bus.outcome = InstallEngine.Outcome(
            success = success,
            packageName = packageName,
            message = message,
            statusCode = status,
            downgradeBlocked = !success && rawMessage.contains("VERSION_DOWNGRADE"),
            testOnlyBlocked = !success && rawMessage.contains("INSTALL_FAILED_TEST_ONLY")
        )

        // 结果通知统一由 InstallController / LiveInstallService 按「通知样式」发，
        // 这里再发一条会重复（以前靠 liveUpdate 开关互斥，现在两档样式都要发）
    }

    /**
     * STATUS_PENDING_USER_ACTION 的处理。
     *
     * 正常情况（我们是系统安装器、或者会话是别的应用建的）：把系统给的确认意图原样
     * 交给系统，让真正的确认界面去处理。
     *
     * 出问题的情况：PUI 用 com.google.android.packageinstaller 装着，但没有
     * INSTALL_PACKAGES（模块没生效）。这时系统给的确认意图会解析回 PUI 自己：
     *
     *   commit → PENDING → InstallActivity 显示确认页 → 点安装 → 再 commit
     *   → 又是 PENDING → …（实测 6 秒 9 次 CONFIRM_INSTALL）
     *
     * 用户在 PUI 的安装页已经点过一次「安装」了，这一次系统确认不该再问一遍，更不该
     * 再 commit 一次。这里改成直接用 root 把会话提交掉（root 机器上 PUI 本来就有
     * [SessionInstaller] 这条路：`pm install-commit`）。root 不可用时给一句明确的
     * 话，而不是继续转圈。
     */
    private fun handlePendingUserAction(
        context: Context,
        confirm: Intent?,
        sessionId: Int,
        packageName: String?
    ) {
        val privileged = PackageUtils.hasInstallPermission(context)
        val selfConfirm = confirm != null && InstallConfirmGuard.resolvesToSelf(context, confirm)
        val loopRisk = !privileged && (selfConfirm || InstallConfirmGuard.wasCommitted(sessionId))

        if (loopRisk) {
            Log.w(
                TAG,
                "confirm loops back to us (session=$sessionId privileged=$privileged self=$selfConfirm); completing as root"
            )
            completeAsRoot(context, sessionId, packageName)
            return
        }

        if (confirm == null) {
            InstallEngine.Bus.outcome = InstallEngine.Outcome(
                success = false,
                packageName = packageName,
                message = tr(
                    "系统要求确认安装，但没有给出确认界面",
                    "The system asked for confirmation but sent no confirmation screen"
                ),
                statusCode = PackageInstaller.STATUS_FAILURE
            )
            return
        }

        runCatching {
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(confirm)
        }.onFailure {
            Log.w(TAG, "start confirm failed", it)
            InstallEngine.Bus.outcome = InstallEngine.Outcome(
                success = false,
                packageName = packageName,
                message = tr(
                    "打不开系统的安装确认界面",
                    "Couldn't open the system install confirmation"
                ),
                statusCode = PackageInstaller.STATUS_FAILURE
            )
        }
    }

    /**
     * 用 root 把会话提交掉。
     *
     * 接收器不能阻塞主线程，所以走 goAsync() + 后台线程；结果写回
     * [InstallEngine.Bus.outcome]，界面（安装页）等的是这个。
     */
    private fun completeAsRoot(context: Context, sessionId: Int, packageName: String?) {
        if (sessionId < 0) {
            InstallEngine.Bus.outcome = InstallEngine.Outcome(
                success = false,
                packageName = packageName,
                message = tr("安装会话无效", "Invalid install session"),
                statusCode = PackageInstaller.STATUS_FAILURE
            )
            return
        }

        val pendingResult = goAsync()
        Thread {
            val outcome = try {
                runBlocking { SessionInstaller.install(sessionId) }
            } catch (t: Throwable) {
                Log.w(TAG, "root commit failed", t)
                InstallEngine.Outcome(
                    success = false,
                    packageName = packageName,
                    message = t.message ?: t.javaClass.simpleName,
                    statusCode = -1
                )
            } finally {
                InstallConfirmGuard.forget(sessionId)
            }

            val message = if (outcome.success) {
                tr("安装成功", "Installed")
            } else {
                tr(
                    "PUI 现在不是系统安装器（没有 INSTALL_PACKAGES），系统的确认又会转回 PUI 自己，" +
                        "所以改用 root 直接提交会话，但也失败了：" + outcome.message,
                    "PUI isn't the system installer right now (no INSTALL_PACKAGES), the system confirmation " +
                        "loops back to PUI, and the root fallback failed too: " + outcome.message
                )
            }

            InstallEngine.Bus.outcome = InstallEngine.Outcome(
                success = outcome.success,
                packageName = packageName,
                message = message,
                statusCode = if (outcome.success) 0 else -1
            )

            // 这条路径没有界面（确认页不会再打开），补一条通知，否则用户什么都看不到
            runCatching {
                val label = packageName ?: tr("安装包", "Package")
                if (outcome.success) {
                    Notifications.showInstalled(context, label, packageName ?: label)
                } else {
                    Notifications.showFailed(context, label, message)
                }
            }.onFailure { Log.w(TAG, "notify failed", it) }

            runCatching { pendingResult.finish() }
        }.start()
    }

    private fun friendlyError(status: Int, raw: String): String {
        val code = raw.substringBefore(":").substringBefore(" ").trim()
        val known = when {
            code.contains("INSTALL_FAILED_ALREADY_EXISTS") -> tr("已存在同包名应用", "An app with the same package name already exists")
            code.contains("INSTALL_FAILED_INVALID_APK") -> tr("安装包无效或已损坏", "The APK is invalid or corrupted")
            code.contains("INSTALL_FAILED_INVALID_URI") -> tr("安装包路径无效", "Invalid APK path")
            code.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE") -> tr("存储空间不足", "Not enough storage")
            code.contains("INSTALL_FAILED_DUPLICATE_PACKAGE") -> tr("已存在同名应用", "An app with the same name already exists")
            code.contains("INSTALL_FAILED_NO_SHARED_USER") -> tr("共享用户不匹配", "Shared user mismatch")
            code.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") -> tr("与已安装版本签名不一致", "Signature doesn't match the installed version")
            code.contains("INSTALL_FAILED_SHARED_USER_INCOMPATIBLE") -> tr("共享用户不兼容", "Incompatible shared user")
            code.contains("INSTALL_FAILED_MISSING_SHARED_LIBRARY") -> tr("缺少共享库", "Missing shared library")
            code.contains("INSTALL_FAILED_REPLACE_COULDNT_DELETE") -> tr("无法覆盖旧版本", "Can't replace the installed version")
            code.contains("INSTALL_FAILED_DEXOPT") -> tr("dex 优化失败", "dex optimization failed")
            code.contains("INSTALL_FAILED_OLDER_SDK") -> tr("应用要求更高的系统版本", "The app requires a newer Android version")
            code.contains("INSTALL_FAILED_NEWER_SDK") -> tr("应用不支持当前系统版本", "The app doesn't support this Android version")
            code.contains("INSTALL_FAILED_TEST_ONLY") -> tr("这是 testOnly 调试包", "This is a testOnly debug build")
            code.contains("INSTALL_FAILED_CPU_ABI_INCOMPATIBLE") -> tr("CPU 架构不兼容", "Incompatible CPU architecture")
            code.contains("INSTALL_FAILED_MISSING_FEATURE") -> tr("设备缺少必需特性", "The device is missing required features")
            code.contains("INSTALL_FAILED_CONTAINER_ERROR") -> tr("安装容器错误", "Install container error")
            code.contains("INSTALL_FAILED_CONFLICTING_PROVIDER") -> tr("ContentProvider 冲突", "ContentProvider conflict")
            code.contains("INSTALL_FAILED_SESSION_INVALID") -> tr("安装会话已失效", "The install session has expired")
            code.contains("INSTALL_FAILED_VERIFICATION_FAILURE") -> tr("安装校验失败", "Install verification failed")
            code.contains("INSTALL_FAILED_PACKAGE_CHANGED") -> tr("安装包在安装过程中被修改", "The APK changed during installation")
            code.contains("INSTALL_FAILED_UID_CHANGED") -> tr("应用 UID 发生变化", "The app's UID changed")
            code.contains("INSTALL_FAILED_VERSION_DOWNGRADE") -> tr("版本低于已安装版本（需允许降级）", "Version is lower than the installed one (downgrade must be allowed)")
            code.contains("INSTALL_FAILED_PERMISSION_MODEL_DOWNGRADE") -> tr("权限模型不支持降级", "The permission model doesn't support downgrades")
            code.contains("INSTALL_PARSE_FAILED") -> tr("解析安装包失败", "Failed to parse the APK")
            status == PackageInstaller.STATUS_FAILURE_ABORTED -> tr("安装已取消", "Install cancelled")
            status == PackageInstaller.STATUS_FAILURE_BLOCKED -> tr("安装被系统拦截", "Install blocked by the system")
            status == PackageInstaller.STATUS_FAILURE_CONFLICT -> tr("与已安装应用冲突", "Conflicts with an installed app")
            status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> tr("与当前系统不兼容", "Incompatible with this Android version")
            status == PackageInstaller.STATUS_FAILURE_INVALID -> tr("安装包无效", "Invalid APK")
            status == PackageInstaller.STATUS_FAILURE_STORAGE -> tr("存储空间不足", "Not enough storage")
            else -> null
        }
        return known ?: raw.ifBlank { tr("未知错误（status=$status）", "Unknown error (status=$status)") }
    }
}
