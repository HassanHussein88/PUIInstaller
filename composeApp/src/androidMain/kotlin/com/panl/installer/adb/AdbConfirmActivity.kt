package com.panl.installer.adb

import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.panl.installer.R
import com.panl.installer.core.ApkInspector
import com.panl.installer.core.InstallerLog
import com.panl.installer.core.Notifications
import com.panl.installer.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Invisible bridge between ColorOS's vendor broadcast and PUI's normal install flow.
 *
 * It freezes and verifies the vendor's stage on a background thread, then opens the
 * regular InstallActivity. All confirmation styles, live notifications, biometric
 * checks, installs, histories and post-install UI remain owned by the original flow.
 */
class AdbConfirmActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_PuiInstaller_Invisible)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val id = intent?.getIntExtra(EXTRA_STAGE, -1) ?: -1
        if (id <= 0) {
            finish()
            return
        }
        val packageHint = intent?.getStringExtra(EXTRA_PACKAGE)
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_TAG, id)
        lifecycleScope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val snapshot = AdbStage.snapshot(applicationContext, id)
                    try {
                        val raw = ApkInspector.inspect(applicationContext, snapshot.base)
                            ?: error(tr("无法解析安装包", "Can't parse this APK"))
                        require(!raw.isSplit) {
                            tr("请从电脑安装完整安装包", "Ask ADB to install the base APK with its splits")
                        }
                        AdbRequest(id, snapshot.dir.absolutePath, raw.packageName)
                    } catch (t: Throwable) {
                        snapshot.dir.deleteRecursively()
                        throw t
                    }
                }
            }
            prepared.onSuccess { request ->
                val launch = Intent(this@AdbConfirmActivity, com.panl.installer.ui.InstallActivity::class.java)
                    .setData(Uri.fromFile(File(request.stageDir, "base.apk")))
                    .also { request.putTo(it) }
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                runCatching { startActivity(launch) }.onSuccess {
                    finish()
                }.onFailure { t ->
                    InstallerLog.record(this@AdbConfirmActivity, "ADB", "launch official install flow failed", t)
                    withContext(Dispatchers.IO) {
                        rejectAdb(applicationContext, request.id, request.packageName)
                        AdbStage.cleanup(applicationContext, request)
                    }
                    Notifications.post(
                        this@AdbConfirmActivity,
                        tr("无法打开安装界面", "Can't open the installer"),
                        t.message ?: t.javaClass.simpleName
                    )
                    finish()
                }
            }.onFailure { t ->
                InstallerLog.record(this@AdbConfirmActivity, "ADB", "stage snapshot failed", t)
                withContext(Dispatchers.IO) {
                    rejectAdb(applicationContext, id, packageHint)
                }
                Notifications.cancelProgress(this@AdbConfirmActivity)
                Notifications.post(
                    this@AdbConfirmActivity,
                    tr("读取 ADB 安装包失败", "Failed to read the ADB package"),
                    t.message ?: t.javaClass.simpleName
                )
                finish()
            }
        }
    }

    companion object {
        const val EXTRA_STAGE = "stage"
        const val EXTRA_PACKAGE = "package"
    }
}
