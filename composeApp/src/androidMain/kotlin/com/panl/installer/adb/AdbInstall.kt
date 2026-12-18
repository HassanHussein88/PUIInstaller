package com.panl.installer.adb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.panl.installer.core.ApkInfo
import com.panl.installer.core.InstallerLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

internal data class AdbInstallOutcome(val status: Int, val message: String) {
    val success: Boolean get() = status == PackageInstaller.STATUS_SUCCESS
}

internal object AdbInstallResults {
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<AdbInstallOutcome>>()

    fun register(requestId: Int): CompletableDeferred<AdbInstallOutcome> =
        CompletableDeferred<AdbInstallOutcome>().also { waiting[requestId] = it }

    fun remove(requestId: Int) {
        waiting.remove(requestId)
    }

    fun deliver(requestId: Int, status: Int, message: String) {
        waiting.remove(requestId)?.complete(AdbInstallOutcome(status, message))
    }
}

class AdbResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ADB_RESULT_ACTION) return
        val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
        if (requestId == -1) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        AdbInstallResults.deliver(requestId, status, message)
    }
}

internal object AdbInstallEngine {
    suspend fun install(
        context: Context,
        requestId: Int,
        info: ApkInfo,
        snapshot: AdbStage.Snapshot,
        onProgress: (Float) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        var sessionId = -1
        try {
            val total = snapshot.files.sumOf { it.length() }.coerceAtLeast(1L)
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(info.packageName)
                setSize(total)
                runCatching { setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED) }
                // Keep the attribution familiar to ADB users while PUI owns and commits the
                // confirmation session. PUI is a privileged system installer on supported ROMs.
                runCatching { setInstallerPackageName("com.android.shell") }
                if (Build.VERSION.SDK_INT >= 33) {
                    runCatching { setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE) }
                }
            }
            sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                var copied = 0L
                snapshot.files.forEachIndexed { index, file ->
                    val name = if (index == 0) "base.apk" else file.name
                    val expected = snapshot.digests[file.name] ?: error("缺少 APK 校验值")
                    session.openWrite(name, 0, file.length()).use { out ->
                        val actual = AdbStage.digest(file, out)
                        require(actual.contentEquals(expected)) { "APK 在确认后发生变化，已取消安装" }
                        session.fsync(out)
                    }
                    copied += file.length()
                    onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                }
                val result = Intent(context, AdbResultReceiver::class.java)
                    .setAction(ADB_RESULT_ACTION)
                    .putExtra(EXTRA_REQUEST_ID, requestId)
                val pending = PendingIntent.getBroadcast(
                    context, sessionId, result,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pending.intentSender)
            }
            Result.success(sessionId)
        } catch (t: Throwable) {
            InstallerLog.record(context, "ADB_INSTALL", "session failed: ${t.message}", t)
            if (sessionId != -1) runCatching { installer.abandonSession(sessionId) }
            Result.failure(t)
        }
    }
}

internal const val ADB_RESULT_ACTION = "com.panl.installer.adb.RESULT"
internal const val EXTRA_REQUEST_ID = "pui_adb_request_id"
