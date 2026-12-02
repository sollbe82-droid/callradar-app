package com.callradar.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * ★★ [2026-12-02] **접근성이 죽은 채로 오래 있는 걸 줄인다.**
 *
 *  ── 왜 만들었나 ──────────────────────────────────────────────
 *  실측(전체 유저 60일): ACC_KILL 1,350건 / 78명. ACC_OFF(337건/30명)의 네 배다.
 *  즉 접근성이 멈추는 주된 이유는 **기사가 끄는 게 아니라 OS 가 프로세스를 죽이는 것**이다.
 *
 *  그런데 죽는 것보다 나쁜 건 **죽은 줄 모르고 오래 있는 것**이다.
 *    공백 중앙값 202분 · 평균 469분 · 최대 10,027분(7일)
 *    근무 중이던 비율 33.6%
 *  세 건 중 한 건은 **일하는 중에** 죽었고, 절반이 3시간 넘게 멈춰 있었다.
 *  그동안 콜은 하나도 안 잡힌다. 기사는 그날 매출이 왜 비는지 알 길이 없다.
 *
 *  ── 왜 포그라운드 서비스로 안 막나 ────────────────────────────
 *  그게 제일 확실한 길이지만 우리는 못 쓴다. 지금 포그라운드 서비스는 전부
 *  foregroundServiceType="location" 이고, 위치는 **근무 중에만** 켜기로
 *  위치기반서비스사업 신고서에 적었다. 대기 중에 위치 타입을 띄우면 그 신고가 거짓이 된다.
 *  specialUse 타입은 플레이 심사에서 정당화를 요구하고, 예전에 그 권한 때문에
 *  심사가 막혀 제거한 이력이 있다(versionCode 5 → 6).
 *
 *  ── 그래서 하는 일 ────────────────────────────────────────────
 *  15분마다 알람으로 **프로세스를 깨운다.** 깨어난 프로세스는 OS 가 접근성을
 *  다시 붙일 확률이 올라가고, 최소한 '죽어 있던 시간'이 짧아진다.
 *  배터리 최적화는 이미 제외를 안내하고 있어서(setExactAndAllowWhileIdle) 동작한다.
 *
 *  포그라운드 서비스가 아니므로 알림도 없고 심사 문제도 없다.
 *  **이건 막는 장치가 아니라 빨리 되살리는 장치다.** 그 한계는 분명히 해 둔다.
 */
object AccKeepAlive {
    private const val TAG = "AccKeepAlive"
    private const val REQ = 7301
    private const val PERIOD_MS = 15 * 60 * 1000L

    private fun pending(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, REQ,
            Intent(ctx, AccKeepAliveReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** 다음 한 번을 예약한다. 알람이 울릴 때마다 스스로 다시 건다(반복 알람은 Doze 에서 늘어진다). */
    fun schedule(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val at = System.currentTimeMillis() + PERIOD_MS
            /* Android 12+ 는 정확 알람에 권한이 필요하다. 없으면 느슨한 알람으로 떨어진다 —
             *  몇 분 늦는 건 상관없다. 중요한 건 '언젠가 깨어난다'는 것이다. */
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx))
        } catch (e: Exception) { Log.w(TAG, "예약 실패: ${e.message}") }
    }

    fun cancel(ctx: Context) {
        try {
            (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(ctx))
        } catch (e: Exception) {}
    }

    /** 자동기록을 쓰기로 한 기기인가. 안 쓰는 기기를 15분마다 깨울 이유는 없다. */
    fun wanted(ctx: Context): Boolean = try {
        val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val entitled = p.getBoolean("is_admin", false) || p.getBoolean("acct_entitled", false) ||
                       p.getBoolean("auto_free_open", false)
        val on = if (p.getBoolean("auto_record_touched", false)) p.getBoolean("auto_record_on", false)
                 else p.getBoolean("auto_record_on", false) || p.getBoolean("auto_free_open", false)
        entitled && on
    } catch (e: Exception) { false }
}

/**
 * 알람이 울리면 여기로 온다. **하는 일은 거의 없다** — 깨어나는 것 자체가 목적이다.
 *  접근성이 살아 있으면 touchAlive 가 흔적을 갱신하고 있을 테니, 그 흔적이
 *  오래됐을 때만 '멈춰 있다'고 본다. 되살리는 건 OS 몫이라 우리가 강제할 수는 없다.
 */
class AccKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        try {
            if (!AccKeepAlive.wanted(ctx)) { AccKeepAlive.cancel(ctx); return }
            val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val seen = p.getLong("acc_seen_at", 0L)
            val stale = seen > 0L && System.currentTimeMillis() - seen > 20 * 60 * 1000L
            if (stale) {
                /* 20분 넘게 흔적이 없다 = 접근성이 멎어 있다.
                 *  깨어난 김에 그 사실을 남긴다. 다음 연결 때 ACC_KILL 로 보고되지만,
                 *  **되살아날 때까지 기다리지 않고 지금 아는 것**이 알림의 재료가 된다. */
                p.edit().putLong("acc_stale_at", System.currentTimeMillis()).apply()
            }
        } catch (e: Exception) {
        } finally {
            AccKeepAlive.schedule(ctx)      // 무슨 일이 있어도 다음 알람은 건다
        }
    }
}
