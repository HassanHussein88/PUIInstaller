package com.panl.installer.adb

import android.app.NotificationManager
import android.content.pm.PackageInstaller
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.panl.installer.core.ApkInfo
import com.panl.installer.core.ApkInspector
import com.panl.installer.core.InstallerLog
import com.panl.installer.i18n.tr
import com.panl.installer.ui.anim.SeamlessActivity
import com.panl.installer.ui.install.ReadySheet
import com.panl.installer.ui.theme.InstallerTheme
import com.panl.pui.PuiButton
import com.panl.pui.PuiButtonStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ColorOS sends ADB confirmations over a vendor broadcast rather than a standard
 * PackageInstaller confirmation session. This screen owns the explicit confirmation
 * and commits a new, verified session only after the user taps install.
 */
class AdbConfirmActivity : SeamlessActivity() {
    private sealed interface ScreenState {
        data object Loading : ScreenState
        data class Ready(val info: ApkInfo, val snapshot: AdbStage.Snapshot) : ScreenState
        data class Installing(val info: ApkInfo, val progress: Float) : ScreenState
        data class Success(val info: ApkInfo) : ScreenState
        data class Failed(val info: ApkInfo?, val message: String, val rejected: Boolean) : ScreenState
    }

    private var requestId = -1
    private var snapshotDir: java.io.File? = null
    private var closing = false
    private var installing = false
    private var state by mutableStateOf<ScreenState>(ScreenState.Loading)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(com.panl.installer.R.style.Theme_PuiInstaller_Sheet)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.isNavigationBarContrastEnforced = false
        runCatching {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
        requestId = intent?.getIntExtra(EXTRA_STAGE, -1) ?: -1
        if (requestId <= 0) {
            finish()
            return
        }
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_TAG, requestId)
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val snapshot = AdbStage.snapshot(applicationContext, requestId)
                    snapshotDir = snapshot.dir
                    val raw = ApkInspector.inspect(applicationContext, snapshot.base)
                        ?: error(tr("无法解析安装包", "Can't parse this APK"))
                    require(!raw.isSplit) { tr("请从电脑安装完整安装包", "Ask ADB to install the base APK with its splits") }
                    val splits = snapshot.files.drop(1)
                    raw.copy(
                        splits = splits,
                        selectedSplits = splits.map { it.absolutePath }.toSet()
                    ) to snapshot
                }
            }
            loaded.onSuccess { (info, snapshot) ->
                state = ScreenState.Ready(info, snapshot)
            }.onFailure { t ->
                InstallerLog.record(this@AdbConfirmActivity, "ADB", "inspect failed", t)
                state = ScreenState.Failed(null, t.message ?: tr("无法读取 ADB 暂存的安装包", "Can't read the APK staged by ADB"), false)
            }
        }
        setContent {
            InstallerTheme(applyCutoutShift = false) {
                BackHandler {
                    when (val current = state) {
                        is ScreenState.Ready -> rejectAndClose(current.info.packageName)
                        is ScreenState.Success -> finish()
                        is ScreenState.Failed -> {
                            if (!current.rejected && current.info != null) {
                                rejectAndClose(current.info.packageName)
                            } else finish()
                        }
                        ScreenState.Loading, is ScreenState.Installing -> Unit
                    }
                }
                Box(
                    Modifier.fillMaxSize().background(Color(0x99000000)).imePadding(),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 3.dp
                    ) {
                        when (val current = state) {
                            ScreenState.Loading -> MessagePanel(
                                title = tr("正在读取 ADB 安装包…", "Reading the APK from ADB…"),
                                message = null,
                                button = null,
                                onClick = {}
                            )
                            is ScreenState.Ready -> Column(Modifier.padding(top = 12.dp, bottom = 8.dp)) {
                                ReadySheet(
                                    info = current.info,
                                    atBottom = true,
                                    onClose = { rejectAndClose(current.info.packageName) },
                                    onInstall = { confirmInstall(current) }
                                )
                            }
                            is ScreenState.Installing -> MessagePanel(
                                title = tr("正在安装，请稍候", "Installing, please wait"),
                                message = "${(current.progress * 100).toInt()}%",
                                button = null,
                                onClick = {},
                                progress = current.progress
                            )
                            is ScreenState.Success -> MessagePanel(
                                title = tr("安装成功", "Installed"),
                                message = "${current.info.label}\n${current.info.packageName}",
                                button = tr("完成", "Done"),
                                onClick = { finish() }
                            )
                            is ScreenState.Failed -> MessagePanel(
                                title = tr("安装未完成", "Installation not completed"),
                                message = current.message,
                                button = tr("关闭", "Close"),
                                onClick = { finish() }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun confirmInstall(ready: ScreenState.Ready) {
        if (installing) return
        installing = true
        state = ScreenState.Installing(ready.info, 0f)
        val waiter = AdbInstallResults.register(requestId)
        lifecycleScope.launch {
            var sessionId = -1
            val started = withContext(Dispatchers.IO) {
                AdbInstallEngine.install(
                    applicationContext, requestId, ready.info, ready.snapshot
                ) { progress ->
                    runOnUiThread {
                        if (state is ScreenState.Installing) state = ScreenState.Installing(ready.info, progress)
                    }
                }
            }
            sessionId = started.getOrDefault(-1)
            if (sessionId == -1) {
                AdbInstallResults.remove(requestId)
                val message = started.exceptionOrNull()?.message ?: tr("创建安装会话失败", "Failed to create the install session")
                val rejected = withContext(Dispatchers.IO) { rejectAdb(requestId, ready.info.packageName) }
                runCatching { ready.snapshot.dir.deleteRecursively() }
                state = ScreenState.Failed(ready.info, message, rejected)
                installing = false
                return@launch
            }
            val outcome = withTimeoutOrNull(180_000L) { waiter.await() }
            if (outcome == null) {
                runCatching {
                    applicationContext.packageManager.packageInstaller.abandonSession(sessionId)
                }
                withContext(Dispatchers.IO) { rejectAdb(requestId, ready.info.packageName) }
                runCatching { ready.snapshot.dir.deleteRecursively() }
                state = ScreenState.Failed(ready.info, tr("等待系统安装结果超时", "Timed out waiting for the system install result"), true)
            } else if (outcome.success) {
                InstallerLog.record(this@AdbConfirmActivity, "ADB", "installed ${ready.info.packageName} id=$requestId")
                runCatching { ready.snapshot.dir.deleteRecursively() }
                state = ScreenState.Success(ready.info)
            } else {
                val rejected = withContext(Dispatchers.IO) { rejectAdb(requestId, ready.info.packageName) }
                runCatching { ready.snapshot.dir.deleteRecursively() }
                state = ScreenState.Failed(
                    ready.info,
                    outcome.message.ifBlank { tr("系统返回错误 ${outcome.status}", "System returned status ${outcome.status}") },
                    rejected
                )
            }
            installing = false
        }
    }

    private fun rejectAndClose(pkg: String?) {
        if (closing) return
        closing = true
        state = ScreenState.Loading
        lifecycleScope.launch {
            val sent = withContext(Dispatchers.IO) { rejectAdb(requestId, pkg) }
            runCatching { snapshotDir?.deleteRecursively() }
            if (!sent) {
                Toast.makeText(
                    this@AdbConfirmActivity,
                    tr("已取消。若电脑仍在等待，请按 Ctrl+C 结束本次命令。", "Cancelled. If ADB is still waiting, press Ctrl+C on the computer."),
                    Toast.LENGTH_LONG
                ).show()
            }
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) runCatching { snapshotDir?.deleteRecursively() }
    }

    companion object {
        const val EXTRA_STAGE = "stage"
    }
}

@androidx.compose.runtime.Composable
private fun MessagePanel(
    title: String,
    message: String?,
    button: String?,
    onClick: () -> Unit,
    progress: Float? = null
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (progress != null) {
            CircularProgressIndicator(progress = { progress.coerceIn(0f, 1f) })
            Spacer(Modifier.height(16.dp))
        }
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        if (!message.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
        if (button != null) {
            Spacer(Modifier.height(22.dp))
            PuiButton(text = button, onClick = onClick, style = PuiButtonStyle.Filled, modifier = Modifier.fillMaxWidth())
        }
    }
}
