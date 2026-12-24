package com.panl.installer.core

import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * 「系统确认意图又指回自己」的防护。
 *
 * 场景：PUI 用 com.google.android.packageinstaller 装着，但没拿到 INSTALL_PACKAGES
 * （模块没生效）。commit 一个会话之后系统不直接装，而是回一个
 * STATUS_PENDING_USER_ACTION，里面带着「确认安装」的 Intent。这个 Intent 由
 * PackageInstallerService 按系统安装器的组件名构造，而那个组件名现在就是我们自己
 * （我们占了这个包名），于是：
 *
 *   commit → PENDING → 我们的确认页 → 点安装 → 再 commit → 又是 PENDING → …
 *
 * 实测 6 秒里 9 次 CONFIRM_INSTALL。这里记两件事，让接收器和确认页都能识别这个环：
 *   1. 哪些会话是「我们已经 commit 过」的（再 commit 一次必然是同一个环）；
 *   2. 系统给的确认 Intent 是不是解析回我们自己。
 */
object InstallConfirmGuard {

    private const val TAG = "InstallConfirmGuard"

    /** 本进程里已经 commit 过的会话。会话 id 是 int，进程内不会重复使用。 */
    private val committedSessions = ConcurrentHashMap.newKeySet<Int>()

    fun markCommitted(sessionId: Int) {
        if (sessionId >= 0) committedSessions.add(sessionId)
    }

    fun wasCommitted(sessionId: Int): Boolean = sessionId >= 0 && committedSessions.contains(sessionId)

    fun forget(sessionId: Int) {
        if (sessionId >= 0) committedSessions.remove(sessionId)
    }

    /**
     * 确认 Intent 是不是落回我们自己的组件。
     *
     * 显式 component 直接比包名；隐式 Intent 用 resolveActivity 解析一次
     * （包可见性对 ACTION_CONFIRM_INSTALL 这类系统 action 的解析没有影响）。
     */
    fun resolvesToSelf(context: Context, confirm: Intent): Boolean {
        // Intent.resolveActivity(PackageManager) 直接返回 ComponentName；
        // 返回 ResolveInfo 的是 PackageManager.resolveActivity(Intent, flags)。
        val component = confirm.component
            ?: runCatching { confirm.resolveActivity(context.packageManager) }.getOrNull()
        val self = component?.packageName == context.packageName
        Log.i(TAG, "confirm target=$component self=$self")
        return self
    }
}
