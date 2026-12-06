package com.vera.pinkvoice.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.ActivityCompat

/**
 * 麦克风权限的三种状态。
 *
 * 以前这里只有一个 `granted: Boolean`，分不出两种很不一样的情况：
 * 「还没申请过」和「被永久拒绝了」。
 *
 * 这两种情况下点按钮调 `launch()` 都会**立刻返回 denied、什么都不弹**——
 * 用户看着按钮能点，实际毫无反应，App 里也没有任何地方能去系统设置开权限。
 */
sealed interface MicPermissionState {
    /** 已经授权，可以直接开监听。 */
    data object Granted : MicPermissionState

    /** 还没被永久拒绝，还能再弹一次系统申请框。 */
    data object NeedsRequest : MicPermissionState

    /** 系统不会再弹申请框了，只能去系统设置里手动开。 */
    data object PermanentlyDenied : MicPermissionState
}

/**
 * 权限状态的判定规则。
 *
 * 单独抽出来是为了能单测——这段逻辑以前散在 Composable 里，
 * 出了"点了没反应"的 bug 也没法复现。
 */
internal object MicPermission {

    /**
     * 决定当前该走哪条路。
     *
     * @param granted 系统里现在是不是已经授权
     * @param rationale 系统认为「该解释一下为什么需要这个权限」。
     *   用户拒绝过一次、但还能再问时为 true；从没申请过、或已被永久拒绝时为 false。
     * @param requestDenied 是不是**刚被系统的申请框拒绝**（申请回调里传进来的 denied）。
     *   这是区分「没问过」和「永久拒绝」的唯一时机——两种情况下 rationale 都是 false。
     * @param previous 上一次已知的状态。永久拒绝这件事要记住：
     *   从系统设置返回时没有申请回调，只能靠它把状态延续下去。
     */
    fun decide(
        granted: Boolean,
        rationale: Boolean,
        requestDenied: Boolean = false,
        previous: MicPermissionState = MicPermissionState.NeedsRequest,
    ): MicPermissionState {
        // 已授权：唯一不用再问系统的状态。
        if (granted) return MicPermissionState.Granted
        // 系统还愿意再问一次 → 还能弹申请框。
        if (rationale) return MicPermissionState.NeedsRequest
        // 刚被拒、而且系统不再提示 → 永久拒绝（再调 launch() 也是白调）。
        if (requestDenied) return MicPermissionState.PermanentlyDenied
        // 已经判定过是永久拒绝的，状态延续到这次检查。
        if (previous == MicPermissionState.PermanentlyDenied) {
            return MicPermissionState.PermanentlyDenied
        }
        // 剩下的都是「还没问过」——可以正常弹申请框。
        return MicPermissionState.NeedsRequest
    }
}

/**
 * 从 Context 里翻出 Activity。
 *
 * Compose 给的 LocalContext 可能被包了一层 ContextWrapper，
 * 直接 `as? Activity` 会拿到 null（于是 rationale 永远查不到）。
 */
internal fun Context.findActivity(): Activity? {
    var ctx: Context = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/**
 * 系统是不是认为「该先解释一下为什么需要麦克风」。
 *
 * true = 用户拒绝过、但还能再弹一次申请框；
 * false = 从没申请过，或者已经被永久拒绝。
 */
internal fun Activity?.shouldShowMicRationale(): Boolean =
    this != null && ActivityCompat.shouldShowRequestPermissionRationale(
        this,
        Manifest.permission.RECORD_AUDIO,
    )

/** 现在是不是已经拿到麦克风权限。 */
internal fun Context.hasMicPermission(): Boolean =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

/**
 * 打开本 App 的系统设置详情页。
 *
 * 永久拒绝之后唯一的出路：系统里手动把麦克风打开。
 */
internal fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    // 不是 Activity 上下文（比如 Application）时必须带 NEW_TASK。
    if (context !is Activity) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        // 极端定制系统上可能没有这个页面——不该让 App 崩。
        android.util.Log.w("PinkVoice", "打不开系统设置页", e)
    }
}
