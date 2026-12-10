package com.callradar.app

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * [2026-12-10] 안드로이드 고급 보호 모드(Advanced Protection) 대응.
 *
 *  안드로이드 17 부터 이 모드를 켜면 '접근성 도구'로 신고된 앱만 접근성을 쓸 수 있다. 이미 켜둔 권한도 회수되고,
 *  모드를 끄기 전엔 다시 켤 수도 없다. 콜레이더는 접근성 도구가 아니고(허위 신고 = 계정 해지) 그렇게 신고하지도 않는다.
 *  → 이 모드가 켜진 폰에서는 자동기록이 **원천적으로** 안 된다. 그런데 앱은 "접근성을 켜주세요"만 반복했다.
 *    켤 수 없는 걸 켜라고 하는 건 거짓 안내다. 이유를 말하고, 끄는 길과 손으로 기록하는 길을 같이 준다.
 *  ▸ 이 모드는 기본으로 꺼져 있다. 켠 기사만 해당된다.
 */
object AdvProtect {
    fun isOn(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return try {
            val m = ctx.getSystemService(android.security.advancedprotection.AdvancedProtectionManager::class.java)
            m?.isAdvancedProtectionEnabled == true
        } catch (e: Throwable) { false }   // 권한·기종 문제로 못 읽으면 '모름' = 기존 안내 그대로
    }

    /** 고급 보호 모드 때문에 자동기록이 막힌 상태면 안내하고 true. (하루 한 번만 띄운다) */
    fun explainIfBlocked(ctx: Context): Boolean {
        if (!isOn(ctx)) return false
        try {
            val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA)
                .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date())
            if (p.getString("adv_protect_told", "") == day) return true
            p.edit().putString("adv_protect_told", day).apply()
            try { Telemetry.log(ctx, "adv_protect_on", "home") } catch (e: Exception) {}
            AlertDialog.Builder(ctx)
                .setTitle("🛡 고급 보호 모드가 켜져 있어요")
                .setMessage("이 폰은 '고급 보호 모드'가 켜져 있어서, 안드로이드가 콜레이더의 자동기록(접근성)을 막고 있어요.\n\n" +
                    "이 상태에서는 접근성을 다시 켤 수 없어요.\n\n" +
                    "• 자동기록을 쓰려면: 설정 → 보안 및 개인정보 보호 → 고급 보호 를 끈 뒤 자동기록을 다시 켜주세요.\n" +
                    "• 그대로 두려면: 운행 기록 버튼(플로팅)으로 시작·완료만 눌러 기록할 수 있어요.")
                .setPositiveButton("보안 설정 열기") { _, _ ->
                    try { ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    catch (e: Exception) { try { ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e2: Exception) {} }
                }
                .setNegativeButton("손으로 기록할게요", null)
                .show()
        } catch (e: Exception) {}
        return true
    }
}
