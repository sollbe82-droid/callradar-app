package com.callradar.app

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 출근을 눌렀는데 자동기록(접근성)이 꺼져 있으면 그 자리에서 한 번 알려준다. (2026-12-07)
 *
 *  실측(11/30 이후 가입 60명): **20%가 접근성을 안 켠 채 출근만 누르고** 운행이 0~1건으로 끝났다.
 *  홈 상단에 한 줄 안내가 있지만, 기사는 출근 버튼만 보고 나간다. 그 순간이 유일하게 확실히 보는 자리다.
 *  ▸ 하루 한 번만 묻는다(매번 막으면 출근 버튼이 귀찮아진다). 출근 자체는 막지 않는다.
 *  ▸ 자동기록을 쓸 수 없는 계정(원스토어 미허가)은 묻지 않는다 — 켜도 안 도는 걸 켜라고 하면 거짓이다.
 */
object AccStartGuard {
    fun accOn(ctx: Context): Boolean =
        (Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services") ?: "")
            .contains(ctx.packageName)

    fun check(ctx: Context) {
        try {
            if (accOn(ctx)) return
            val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val allowed = BuildConfig.FLAVOR == "play" ||
                p.getBoolean("is_admin", false) || p.getBoolean("acct_entitled", false) || p.getBoolean("auto_free_open", false)
            if (!allowed) return
            if (AdvProtect.explainIfBlocked(ctx)) return   // [2026-12-10] 켤 수 없는 상태 — 켜라고 하지 않는다
            val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA)
                .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date())
            if (p.getString("acc_start_asked", "") == day) return
            p.edit().putString("acc_start_asked", day).apply()
            AlertDialog.Builder(ctx)
                .setTitle("🤖 자동기록이 꺼져 있어요")
                .setMessage("지금은 운행이 자동으로 기록되지 않아요.\n\n자동기록을 켜면 카카오T·우버·티머니 콜을 탈 때마다 출발·도착·요금이 저절로 남아요. 한 번만 켜두면 돼요.")
                .setPositiveButton("켜러 가기") { _, _ ->
                    try {
                        ctx.startActivity(Intent(ctx, AutoRecordConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        try { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e2: Exception) {}
                    }
                }
                .setNegativeButton("오늘은 손으로 기록", null)
                .show()
        } catch (e: Exception) {}
    }
}
