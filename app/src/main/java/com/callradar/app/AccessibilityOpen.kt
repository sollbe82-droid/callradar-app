package com.callradar.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings

/**
 * 콜레이더 접근성 화면으로 **바로** 보낸다.
 *
 * ★ 왜 따로 뺐나 (2026-11-30)
 *   같은 딥링크 코드가 FirstRunSetup·HomeScreen·SetupAllPopup·SetupGuideScreen 에
 *   흩어져 있었다. 접근성은 기사가 제일 많이 막히는 지점이고, 그 입구가 파일마다
 *   다르게 구현돼 있으면 한 곳을 고쳐도 다른 곳은 옛 방식으로 남는다 —
 *   정관: 같은 지표의 가드가 파일마다 다르면 이미 사고가 난 것. 입구도 같다.
 *
 * ACCESSIBILITY_DETAILS_SETTINGS 는 전체 목록이 아니라 **콜레이더 항목 하나**를 연다.
 * 기사가 목록에서 '콜레이더'를 찾아 헤매지 않는다. 안 되는 기기에서만 전체 목록으로 떨어진다.
 */
object AccessibilityOpen {
    fun go(ctx: Context) {
        try {
            val cn = ComponentName(ctx, NaviIntentReceiver::class.java).flattenToString()
            ctx.startActivity(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra("android.provider.extra.COMPONENT_NAME", cn)
                .putExtra(":settings:show_fragment_args",
                    Bundle().apply { putString(":settings:fragment_args_key", cn) })
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e2: Exception) {}
        }
    }
}
