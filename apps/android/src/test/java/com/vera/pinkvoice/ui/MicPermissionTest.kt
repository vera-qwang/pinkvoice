package com.vera.pinkvoice.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 麦克风权限的判定规则。
 *
 * 这段逻辑以前散在 Composable 里，出过"点了按钮毫无反应"的 bug：
 * 永久拒绝之后调 `launch()` 会**立刻返回 denied、什么都不弹**，
 * 而代码分不出「还没申请过」和「被永久拒绝了」，
 * 于是用户既看不到原因，也找不到去系统设置的路。
 *
 * 这里守住三件事：
 * 1. 没申请过 → 还能正常弹系统框
 * 2. 被拒了但系统说"还能再问" → 还能弹框
 * 3. 被拒了而且系统不再提示 → 认成永久拒绝（只能去系统设置）
 */
class MicPermissionTest {

    /** 第一次进 App：还没申请过。这时不该被判成永久拒绝。 */
    @Test
    fun firstRunNeedsRequest() {
        val state = MicPermission.decide(
            granted = false,
            rationale = false,
        )
        assertEquals(MicPermissionState.NeedsRequest, state)
    }

    /** 申请被拒，但系统认为还能再问一次 → 还能弹框。 */
    @Test
    fun deniedButRationaleStillNeedsRequest() {
        val state = MicPermission.decide(
            granted = false,
            rationale = true,
            requestDenied = true,
        )
        assertEquals(MicPermissionState.NeedsRequest, state)
    }

    /**
     * 申请被拒，而且系统不再提示 → 永久拒绝。
     *
     * Android 11+ 连续拒绝两次就是这个状态：再调 launch() 也是白调。
     */
    @Test
    fun deniedWithoutRationaleIsPermanent() {
        val state = MicPermission.decide(
            granted = false,
            rationale = false,
            requestDenied = true,
        )
        assertEquals(MicPermissionState.PermanentlyDenied, state)
    }

    /** 已授权：什么都不用问。 */
    @Test
    fun grantedIsGranted() {
        val state = MicPermission.decide(
            granted = true,
            rationale = false,
        )
        assertEquals(MicPermissionState.Granted, state)
    }

    /** 已授权时，别的信号都不该把它降级。 */
    @Test
    fun grantedWinsOverEverythingElse() {
        val state = MicPermission.decide(
            granted = true,
            rationale = true,
            requestDenied = true,
            previous = MicPermissionState.PermanentlyDenied,
        )
        assertEquals(MicPermissionState.Granted, state)
    }

    /**
     * 从系统设置返回、用户已经开了权限 → 恢复成已授权。
     *
     * 这是"去系统设置 → 授权 → 回来"这条路的最后一环：
     * 按钮必须立刻变回「开始监听」，不能还停在"去系统设置"。
     */
    @Test
    fun grantedAfterSettingsRoundTrip() {
        val state = MicPermission.decide(
            granted = true,
            rationale = false,
            previous = MicPermissionState.PermanentlyDenied,
        )
        assertEquals(MicPermissionState.Granted, state)
    }

    /** 从系统设置返回、还是没开 → 保持永久拒绝（别让用户又点一次没反应的申请）。 */
    @Test
    fun stillDeniedAfterSettingsRoundTrip() {
        val state = MicPermission.decide(
            granted = false,
            rationale = false,
            previous = MicPermissionState.PermanentlyDenied,
        )
        assertEquals(MicPermissionState.PermanentlyDenied, state)
    }

    /** 用户在设置里撤销了权限 → 又可以正常申请（系统会重新弹框）。 */
    @Test
    fun revokedInSettingsCanRequestAgain() {
        val state = MicPermission.decide(
            granted = false,
            rationale = false,
            previous = MicPermissionState.Granted,
        )
        assertEquals(MicPermissionState.NeedsRequest, state)
    }

    /** 系统又肯弹框了（用户改了设置）→ 从永久拒绝回到"还能申请"。 */
    @Test
    fun permanentCanBecomeRequestableAgain() {
        val state = MicPermission.decide(
            granted = false,
            rationale = true,
            requestDenied = true,
            previous = MicPermissionState.PermanentlyDenied,
        )
        assertEquals(MicPermissionState.NeedsRequest, state)
    }
}
