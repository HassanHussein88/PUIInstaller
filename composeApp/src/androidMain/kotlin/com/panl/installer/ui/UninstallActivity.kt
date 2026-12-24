package com.panl.installer.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.panl.installer.ui.anim.SeamlessActivity
import com.panl.installer.ui.theme.InstallerTheme
import com.panl.installer.ui.uninstall.UninstallController
import com.panl.installer.ui.uninstall.UninstallScreen

/**
 * 卸载 / 应用信息页。
 *
 * 同时承担三种入口：
 *  - `ACTION_DELETE` / `ACTION_UNINSTALL_PACKAGE`（设置、桌面长按卸载）
 *  - `ACTION_SHOW_APP_INFO`（LibChecker 等工具点应用图标）
 *  - 应用内部的「已安装应用」列表
 *
 * API 37（ColorOS 17）上这个页面曾经在 framework 里就崩了：
 *
 *   java.lang.RuntimeException: Unable to start activity ComponentInfo{...UninstallActivity}
 *     Caused by: java.lang.NullPointerException: Attempt to invoke virtual method
 *     'void android.content.res.Resources.addLoaders(...)' on a null object reference
 *       at android.app.ActivityThread.performLaunchActivity
 *
 * 这一行在 AOSP 里是 `activityBaseContext.getResources().addLoaders(...)`：
 * Activity 的 base context 没建出 Resources（ResourcesManager 那条路返回了 null），
 * 崩在 onCreate **之前**，应用层 catch 不到。所以能做的只有两件事：
 *   1. 清单里把这个 Activity 声明成和能正常启动的页面完全一样的形态
 *      （普通主题、不加 launchMode，见 AndroidManifest.xml）；
 *   2. 自己 onCreate 里每一处碰窗口/资源的地方都包一层，真出错就 finish，
 *      不要连累整个进程。
 */
class UninstallActivity : SeamlessActivity() {

    private lateinit var controller: UninstallController

    override fun onCreate(savedInstanceState: Bundle?) {
        // enableEdgeToEdge 会去读窗口 inset / 资源，资源异常时先别让它把进程带走
        runCatching { enableEdgeToEdge() }
            .onFailure { Log.w(TAG, "enableEdgeToEdge failed", it) }
        super.onCreate(savedInstanceState)
        controller = UninstallController(this)
        setContent {
            InstallerTheme {
                UninstallScreen(controller = controller, onClose = { finish() })
            }
        }
        controller.handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::controller.isInitialized) controller.handleIntent(intent)
    }

    companion object {
        /** 应用内「已安装应用」列表点进来时带的包名。 */
        const val EXTRA_PACKAGE = "com.panl.installer.extra.PACKAGE"

        private const val TAG = "UninstallActivity"
    }
}
