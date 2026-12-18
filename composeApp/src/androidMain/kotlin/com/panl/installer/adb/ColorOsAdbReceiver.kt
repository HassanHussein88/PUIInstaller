package com.panl.installer.adb

import android.app.NotificationChannel
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Process
import com.panl.installer.core.InstallerLog
import com.panl.installer.core.RootShell
import com.panl.installer.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val COLOR_OS_PERMISSION = "oplus.permission.OPLUS_COMPONENT_SAFE"
internal const val ADB_ACTION = "oplus.intent.action.OPLUS_INSTALL_FROM_ADB"
internal const val NOTIFICATION_TAG = "coloros-adb"
private const val CHANNEL = "coloros-adb-confirm"

/** The vendor broadcasts to the current user, not a specific package. Only one variant may handle it. */
class ColorOsAdbReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ADB_ACTION || isInitialStickyBroadcast) return
        val pm = context.packageManager
        val permission = runCatching { pm.getPermissionInfo(COLOR_OS_PERMISSION, 0) }.getOrElse {
            InstallerLog.record(context, "ADB", "ignore: vendor permission unavailable")
            return
        }
        val confirmer = runCatching {
            pm.resolveActivity(
                Intent("android.content.pm.action.CONFIRM_INSTALL"),
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        }.getOrNull()
        val trusted = permission.packageName == "oplus" &&
            permission.protection == PermissionInfo.PROTECTION_SIGNATURE &&
            pm.getPackageUid(permission.packageName, 0) == Process.SYSTEM_UID &&
            // system_server sends this broadcast without a caller UID on this ROM.
            // The signature-protected receiver permission is the authoritative sender gate.
            (sentFromUid == Process.SYSTEM_UID || sentFromUid == Process.INVALID_UID) &&
            confirmer == context.packageName
        if (!trusted) {
            InstallerLog.record(
                context, "ADB",
                "ignore: trust mismatch (permission=${permission.packageName}/${permission.protection}, " +
                    "sender=$sentFromUid, confirmer=$confirmer)"
            )
            return
        }

        // Rebuild an explicit, private request. Never forward callerpkg, URI grants or install flags.
        val id = runCatching {
            AdbStage.sessionId(intent.getStringExtra("apkPath"), intent.getIntExtra("installFlags", 0))
        }.getOrNull() ?: run {
            InstallerLog.record(
                context, "ADB",
                "ignore: invalid stage (flags=${intent.getIntExtra("installFlags", 0)})"
            )
            return
        }
        val launch = Intent(context, AdbConfirmActivity::class.java)
            .putExtra(AdbConfirmActivity.EXTRA_STAGE, id)
            // Only used to answer ColorOS when the staged APK cannot be inspected.
            // The accepted install request gets its package name from the APK manifest.
            .putExtra(AdbConfirmActivity.EXTRA_PACKAGE, intent.getStringExtra("packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        InstallerLog.record(context, "ADB", "request id=$id")
        // A blocked background activity launch can return without throwing. Keep a tap target
        // until the activity actually starts; never install directly from a notification.
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)!!
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, tr("ADB 安装确认", "ADB install requests"), NotificationManager.IMPORTANCE_HIGH))
            val tap = PendingIntent.getActivity(context, id, launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(NOTIFICATION_TAG, id, Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(tr("电脑请求通过 ADB 安装应用", "ADB installation requested"))
                .setContentText(tr("点按查看应用并确认", "Tap to review the app"))
                .setContentIntent(tap).setAutoCancel(true).setTimeoutAfter(180_000).build())
        }.onFailure { InstallerLog.record(context, "ADB", "notification unavailable", it) }
        runCatching { context.startActivity(launch) }
            .onFailure { InstallerLog.record(context, "ADB", "open confirmation from notification", it) }
    }
}

internal suspend fun rejectAdb(context: Context, id: Int, pkg: String?): Boolean = withContext(Dispatchers.IO) {
    if (pkg.isNullOrBlank() || !Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(pkg)) {
        return@withContext false
    }
    val path = AdbStage.path(id)
    val cancel = Intent("oplus.intent.action.OPLUS_ADB_INSTALL_CANCEL")
        .setPackage("android").putExtra("apkPath", path).putExtra("packageName", pkg)
    if (context.checkSelfPermission(COLOR_OS_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
        val sent = runCatching { context.sendBroadcast(cancel) }.isSuccess
        if (sent) {
            InstallerLog.record(context, "ADB", "cancel id=$id via vendor permission")
            return@withContext true
        }
    }
    // An AOSP/testkey build cannot hold ColorOS's signature permission. In the module/root
    // scenario, let system uid authorize the same vendor cancellation broadcast instead.
    val command = "/system/bin/am broadcast -a oplus.intent.action.OPLUS_ADB_INSTALL_CANCEL " +
        "-p android --es apkPath $path --es packageName $pkg"
    val sent = runCatching {
        val (ok, output) = RootShell.run(command, timeoutSec = 8)
        ok && output.contains("Broadcast completed")
    }.getOrDefault(false)
    InstallerLog.record(context, "ADB", "cancel id=$id via root=$sent")
    sent
}
