package com.panl.installer.corepatch.hook

import android.annotation.SuppressLint
import android.os.Build
import com.panl.installer.corepatch.Config
import com.panl.installer.corepatch.XposedHelper.hookAfter
import com.panl.installer.corepatch.XposedHelper.hostClassLoader
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 放行 testOnly 测试包（Android 13+）。
 *
 * 系统在 `InstallPackageHelper.preparePackage()` 里检查
 * `parsedPackage.isTestOnly() && (installFlags & INSTALL_ALLOW_TEST) == 0`
 * → 抛 `INSTALL_FAILED_TEST_ONLY`。installFlags 来自 `InstallRequest.getInstallFlags()`，
 * 这里在返回值上补 INSTALL_ALLOW_TEST，等于让这次安装带上 `pm install -t`。
 *
 * 另外 Android 15+ 的 `PackageInstallerService` 建会话时会检查
 * `INSTALL_TEST_ONLY_PACKAGE` 签名权限，没有就把 ALLOW_TEST 清掉 —— 光在应用侧
 * 反射写进 SessionParams 也不够。本 hook 在真正校验的入口补标志：
 *  - 发起安装的包是本安装器（com.android.packageinstaller / com.google...）时始终放行；
 *  - 开关打开时放行所有来源（等同全局 `pm install -t`）。
 */
object TestOnlyHook : BaseHook() {
    override val name = "TestOnlyHook"

    private const val INSTALL_ALLOW_TEST = 0x00000004
    private val INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller"
    )

    @SuppressLint("PrivateApi")
    override fun hook() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val installRequestClazz = runCatching {
            hostClassLoader.loadClass("com.android.server.pm.InstallRequest")
        }.getOrNull() ?: return

        val getInstallFlags = installRequestClazz.declaredMethods.firstOrNull { m ->
            m.name == "getInstallFlags" &&
                m.parameterCount == 0 &&
                m.returnType == Int::class.javaPrimitiveType
        } ?: return

        val getInstallSource = installRequestClazz.declaredMethods.firstOrNull { m ->
            m.name == "getInstallSource" && m.parameterCount == 0
        }
        val initiatingField: Field? = runCatching {
            hostClassLoader.loadClass("com.android.server.pm.InstallSource")
                .getDeclaredField("mInitiatingPackageName")
                .apply { isAccessible = true }
        }.getOrNull()

        hookAfter(getInstallFlags) { callback ->
            val current = callback.result as? Int ?: return@hookAfter
            if ((current and INSTALL_ALLOW_TEST) != 0) return@hookAfter
            val allowed = Config.isBypassTestOnlyEnabled() ||
                isFromOurInstaller(callback.thisObject, getInstallSource, initiatingField)
            if (allowed) callback.result = current or INSTALL_ALLOW_TEST
        }
    }

    /** 这次安装是不是本安装器发起的（会话的 initiating package 是我们自己）。 */
    private fun isFromOurInstaller(
        request: Any?,
        getInstallSource: Method?,
        initiatingField: Field?
    ): Boolean {
        if (request == null || getInstallSource == null || initiatingField == null) return false
        return runCatching {
            val source = getInstallSource.invoke(request) ?: return@runCatching false
            val pkg = initiatingField.get(source) as? String ?: return@runCatching false
            pkg in INSTALLER_PACKAGES
        }.getOrDefault(false)
    }
}
