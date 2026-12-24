package com.panl.installer.ui.anim

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import android.view.View

/**
 * 页面转场的统一入口。
 *
 * 上游这里接的是金标联盟 SharedViewKit（gsai.sdk:sharedview-kit），走
 * http://nexus.itgsa.com 这个内网 Maven，AAR 本身是 ITGSA 的专有许可、只发给
 * 授权伙伴。本 fork 把它去掉了，原因有两个：
 *   1. GitHub Actions 的构建机拉不到那个内网仓库，构建会直接失败；
 *   2. 把专有 AAR 提交进一个公开仓库再分发，不符合它的许可。
 *
 * 影响只有一个：ColorOS 上那套「一镜到底」的无缝转场动画没有了。页面切换退回
 * 主题里的 windowAnimationStyle（横向滑入 + 视差，见 values/themes.xml 的
 * Animation.PuiInstaller.Nav），和「设备不支持一镜到底」时的表现完全一致。
 * 安装 / 卸载 / 设置 / 历史等所有功能都不受影响。
 *
 * 对外 API 形状（supported / openFromCard / openFromView / back / cancel）
 * 与原来保持一致，调用点一行都不用改。
 */
object SeamlessNav {

    private const val TAG = "SeamlessNav"

    /** 没有 SharedViewKit 就永远走普通跳转。 */
    val supported: Boolean = false

    /** 从卡片跳转：没有 kit，直接把 Intent 交给系统。 */
    fun openFromCard(
        context: Context,
        intent: Intent,
        thumb: Bitmap?,
        bounds: Rect?,
        radiusPx: Float,
        color: Int = 0
    ) {
        start(context, intent)
    }

    /** 从真实 View 跳转：同上。 */
    fun openFromView(
        context: Context,
        intent: Intent,
        source: View?,
        radiusPx: Float = 0f,
        color: Int = 0
    ) {
        start(context, intent)
    }

    /** 退出当前页面：没有 kit，就是普通 finish。 */
    fun back(activity: Activity) {
        activity.finish()
    }

    /** 需要中断动画时用；没有动画可中断。 */
    fun cancel() = Unit

    private fun start(context: Context, intent: Intent) {
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "startActivity failed: $intent", it) }
    }
}
