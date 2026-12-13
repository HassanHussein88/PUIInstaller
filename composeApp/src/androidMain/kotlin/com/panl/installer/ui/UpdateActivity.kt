package com.panl.installer.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.panl.installer.ui.anim.SeamlessActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.panl.installer.R
import com.panl.installer.core.UpdateChecker
import com.panl.installer.ui.main.appVersion
import com.panl.installer.i18n.tr
import com.panl.installer.ui.theme.InstallerTheme
import com.panl.pui.PuiIcon
import com.panl.pui.PuiIconView
import com.panl.pui.puiEdgeHaptic
import com.panl.pui.puiProgressiveTopBlur
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 系统更新页（OTA）。
 *
 * 顶部是圆角大图（这里用渐变代替实拍图，随主题走），中间是版本信息，
 * 下面是更新日志：有新版显示新版的日志，已是最新就显示 GitHub 上当前版本的日志，
 * 完全没网就整块隐藏 —— 空着一个「更新日志」标题比不显示更难看。
 */
class UpdateActivity : SeamlessActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            InstallerTheme {
                UpdateScreen(onClose = { finish() })
            }
        }
    }

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, UpdateActivity::class.java))
        }
    }
}

private sealed interface OtaState {
    data object Loading : OtaState
    data class Ready(val release: UpdateChecker.Release, val hasUpdate: Boolean) : OtaState
    /** 检查失败（没网 / 被拦 / 限流）：不显示日志 */
    data class Failed(val reason: String) : OtaState
}

@Composable
private fun UpdateScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current
    val current = remember { appVersion(context) }

    var state by remember { mutableStateOf<OtaState>(OtaState.Loading) }
    var checking by remember { mutableStateOf(false) }

    suspend fun runCheck() {
        if (checking) return
        checking = true
        // 按当前包名挑资产：Google 变体只下 -google 那份，否则包名对不上装不上
        val flavor = UpdateChecker.flavorOf(context)
        val r = withContext(Dispatchers.IO) { UpdateChecker.fetchLatest(flavor) }
        state = r.fold(
            onSuccess = { rel -> OtaState.Ready(rel, UpdateChecker.isNewer(rel.version, current)) },
            onFailure = { e -> OtaState.Failed(e.message ?: tr("网络不可用", "Network unavailable")) }
        )
        checking = false
    }

    LaunchedEffect(Unit) { runCheck() }

    val ready = state as? OtaState.Ready

    // 下载更新：进度用于按钮上的百分比，downloading 期间禁用重复点击
    var downloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<Float?>(null) }

    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val settings = com.panl.installer.core.Settings.get(context)
    // 用主题实际生效的背景亮度判断明暗，比读设置里的开关靠谱（还有跟随系统的情况）
    val isDark = scheme.surface.luminance() < 0.5f

    Box(
        Modifier
            .fillMaxSize()
            .background(scheme.background)
    ) {
    Column(Modifier.fillMaxSize()) {

        // 滚动区 + 底部渐隐：内容不会在按钮上方被「一刀切」，
        // 而是逐渐淡出，暗示还能继续往下滑
        Box(Modifier.weight(1f)) {
        val statusTop = androidx.compose.foundation.layout.WindowInsets.statusBars
            .asPaddingValues().calculateTopPadding()
        // 模糊区就是标题栏本身的高度：再高就会把首屏的卡片也糊掉，
        // 同时内容顶距也用这个值 —— 卡片正好从标题下方开始
        val topBarH = statusTop + 52.dp
        Column(
            Modifier
                .fillMaxSize()
                .then(
                    // 顶部渐进模糊：滑上来的内容被逐层虚化，半径跟设置里的「顶部模糊」走
                    if (settings.blurEnabled) {
                        Modifier.puiProgressiveTopBlur(
                            height = topBarH,
                            maxRadius = (settings.topBlurPx / density).dp
                        )
                    } else Modifier
                )
                .verticalScroll(rememberScrollState())
                // 滚到顶/到底给一下轻触感，和其它页面一致
                .puiEdgeHaptic()
                .padding(start = 16.dp, end = 16.dp, bottom = 84.dp)
                .padding(top = topBarH + 4.dp)
        ) {
            // ── 顶部大图：直接用壁纸，标题压在左下角 ────────────────────
            // 2:1 长矩形：宽高比固定，图用 Crop 裁（源图是正方形，上下会被切掉，
            // 这图本身就是纯渐变，切哪一块都看不出）
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f)
                    .clip(RoundedCornerShape(24.dp))
            ) {
                androidx.compose.foundation.Image(
                    // 亮色用浅绿壁纸、暗色用深紫壁纸
                    painter = androidx.compose.ui.res.painterResource(
                        if (isDark) R.drawable.ota_banner else R.drawable.ota_banner_light
                    ),
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Text(
                    tr("PUI 安装器", "PUI Installer"),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    // 浅色壁纸上白字看不清，换成近黑
                    color = if (isDark) Color.White else Color(0xFF22262B),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 22.dp, bottom = 20.dp, end = 22.dp)
                )
            }

            Spacer(Modifier.height(14.dp))

            // ── 版本信息卡 ────────────────────────────────────────────
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(scheme.surfaceContainerLow)
                    .padding(horizontal = 18.dp, vertical = 4.dp)
            ) {
                OtaRow(tr("当前版本", "Current"), current)
                val latest = ready?.release?.version
                if (latest != null) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(scheme.outlineVariant.copy(alpha = 0.35f))
                    )
                    OtaRow(tr("最新版本", "Latest"), latest)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(scheme.outlineVariant.copy(alpha = 0.35f))
                )
                OtaRow(
                    tr("状态", "Status"),
                    when (val s = state) {
                        is OtaState.Loading -> tr("检查中…", "Checking…")
                        is OtaState.Ready -> if (s.hasUpdate) tr("有可用更新", "Update available") else tr("已是最新", "Up to date")
                        is OtaState.Failed -> tr("未联网", "Offline")
                    }
                )
            }

            // ── 更新日志（没网就整块不显示） ───────────────────────────
            val notes = ready?.release?.notes?.trim().orEmpty()
            if (state !is OtaState.Failed) {
                Spacer(Modifier.height(14.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(scheme.surfaceContainerLow)
                        .padding(18.dp)
                ) {
                    Text(
                        if (ready?.hasUpdate == true) tr("更新日志", "What's new")
                        else tr("当前版本日志", "Release notes"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        when {
                            state is OtaState.Loading -> tr("正在获取…", "Loading…")
                            notes.isNotBlank() -> notes
                            else -> tr("该版本没有填写更新说明", "No release notes for this version")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                }
            } else if (state is OtaState.Failed) {
                Spacer(Modifier.height(14.dp))
                Text(
                    (state as OtaState.Failed).reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }

            Spacer(Modifier.height(20.dp))
        }

            // 渐隐层：只画不挡点击（没有 clickable），盖住滚动区最后 84dp
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(84.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, scheme.background)
                        )
                    )
            )
        }

        // ── 底部两个圆形按钮 ────────────────────────────────────────────
        Row(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 18.dp, top = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val canDownload = ready?.hasUpdate == true && !ready.release.apkUrl.isNullOrBlank() && !downloading

            CircleAction(
                label = if (checking) tr("检查中…", "Checking…") else tr("检查更新", "Check"),
                painter = R.drawable.ic_refresh,
                filled = true,
                onClick = { if (!checking) scope.launch { runCheck() } }
            )
            Spacer(Modifier.width(40.dp))
            CircleAction(
                label = when {
                    downloading -> downloadProgress?.let { "${(it * 100).toInt()}%" }
                        ?: tr("下载中…", "Downloading…")
                    else -> tr("下载更新", "Download")
                },
                painter = R.drawable.ic_document_download,
                filled = downloading,
                enabled = canDownload,
                onClick = {
                    val url = ready?.release?.apkUrl ?: return@CircleAction
                    if (downloading) return@CircleAction
                    scope.launch {
                        downloading = true
                        downloadProgress = null
                        val result = withContext(Dispatchers.IO) {
                            com.panl.installer.core.ApkDownloader(context).download(url) { received, total, _ ->
                                if (total > 0) downloadProgress = received.toFloat() / total
                            }
                        }
                        downloading = false
                        downloadProgress = null
                        when (result) {
                            is com.panl.installer.core.ApkDownloader.Result.Success -> {
                                // 兜底校验：下到的包必须和本机安装器同包名。
                                // 两个变体（AOSP / google）各发一份 APK，选错了装上去就是
                                // INSTALL_FAILED_UPDATE_INCOMPATIBLE，这里提前拦下并说清楚。
                                val got = withContext(Dispatchers.IO) {
                                    com.panl.installer.core.ApkInspector.inspect(context, result.file)
                                }
                                if (got != null && got.packageName != context.packageName) {
                                    android.widget.Toast.makeText(
                                        context,
                                        tr(
                                            "下到的是 ${got.packageName} 的包，和当前安装器（${context.packageName}）对不上",
                                            "Downloaded ${got.packageName}, which doesn't match this installer (${context.packageName})"
                                        ),
                                        android.widget.Toast.LENGTH_LONG
                                    ).show()
                                    return@launch
                                }
                                // 交给安装页：content:// + 临时授权，避免 FileUriExposedException
                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                    context, "${context.packageName}.files", result.file
                                )
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, "application/vnd.android.package-archive")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    setClassName(context, "com.panl.installer.ui.InstallActivity")
                                }
                                runCatching { context.startActivity(intent) }
                            }

                            is com.panl.installer.core.ApkDownloader.Result.Failure ->
                                android.widget.Toast.makeText(context, result.message, android.widget.Toast.LENGTH_LONG).show()

                            com.panl.installer.core.ApkDownloader.Result.NeedsWeb ->
                                android.widget.Toast.makeText(
                                    context,
                                    tr("下载被站点拦截，请到 GitHub 手动下载", "Blocked by the host — download manually from GitHub"),
                                    android.widget.Toast.LENGTH_LONG
                                ).show()

                            com.panl.installer.core.ApkDownloader.Result.Cancelled -> Unit
                        }
                    }
                }
            )
            Spacer(Modifier.width(40.dp))
            CircleAction(
                label = "GitHub",
                painter = R.drawable.ic_code_1,
                filled = false,
                onClick = {
                    runCatching { uriHandler.openUri("https://github.com/sakurakingfifth-debug/PUIInstaller") }
                }
            )
        }
    }

        // 浮在最上层的标题栏：本身透明，内容滑上来时靠下面的渐进模糊虚化
        Row(
            Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 8.dp, end = 16.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                PuiIconView(
                    PuiIcon.ChevronRight,
                    Modifier
                        .size(20.dp)
                        .rotate(180f),
                    tint = scheme.onSurface
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                tr("软件更新", "Software update"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface
            )
        }
    }
}

@Composable
private fun OtaRow(key: String, value: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(key, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
        Spacer(Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurfaceVariant
        )
    }
}

@Composable
private fun CircleAction(
    label: String,
    painter: Int,
    filled: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(58.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !enabled -> scheme.surfaceContainerHigh.copy(alpha = 0.5f)
                        filled -> scheme.primary
                        else -> scheme.surfaceContainerHigh
                    }
                )
                .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
            contentAlignment = Alignment.Center
        ) {
            androidx.compose.foundation.Image(
                painter = androidx.compose.ui.res.painterResource(painter),
                contentDescription = label,
                modifier = Modifier.size(24.dp),
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                    when {
                        !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.4f)
                        filled -> scheme.onPrimary
                        else -> scheme.onSurfaceVariant
                    }
                )
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.4f)
        )
    }
}
