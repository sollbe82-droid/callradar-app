package com.callradar.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.TimeZone

/**
 * 아침 알림 한 장 — 앱을 안 열어도 비어 있는 돈과 지난주 성적을 본다. (2026-12-07)
 *
 *  ── 왜 ──────────────────────────────────────────────────────
 *  호출료·통행료 입력 창이 홈 안에만 있어서 7일 동안 150건이 0원으로 남았다(서버 실측).
 *  기사는 홈을 매일 보지 않는다. 알림창은 매일 본다.
 *   · 빈 게 있으면:   "🚕 호출료 3건 · 🛣️ 통행료 1건 · 0원 운행 2건 비어 있어요 — 눌러서 넣기"
 *   · 월요일이면:     "📊 지난주 ○○만원 · 운행 N건 · 전주 대비 +x% · 최고 MM/DD"
 *   · 둘 다 없으면 아무것도 보내지 않는다(매일 울리면 끈다).
 *
 *  ── 시각 ────────────────────────────────────────────────────
 *  매일 10:10(KST). 야간 기사는 잘 시간이고 주간 기사는 이미 나와 있다 — 둘 다 소리 없이
 *  알림창에 남아 있다가 폰을 열 때 보이도록 '기본' 중요도로 보낸다(진동·소리로 깨우지 않는다).
 *  하루에 한 번만 보낸다(prefs 의 날짜로 막는다). 알람은 재부팅하면 사라지므로 접근성이 다시
 *  붙을 때(NaviIntentReceiver.onServiceConnected) arm() 을 다시 부른다.
 */
object DailyNudge {
    private const val CH = "callradar_daily"
    private const val NID = 4300

    private fun nextAt(): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul"))
        val now = c.timeInMillis
        c.set(Calendar.HOUR_OF_DAY, 10); c.set(Calendar.MINUTE, 10); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        if (c.timeInMillis <= now) c.add(Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis
    }

    fun arm(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(ctx, NID, Intent(ctx, DailyNudgeReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // 정확할 필요가 없다 — 몇 분 늦어도 뜻이 산다. 배터리에 순한 느슨한 알람.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt(), pi)
        } catch (e: Exception) {}
    }

    private fun todayKey(): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul"))
        return "%04d-%02d-%02d".format(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** 알람이 울렸을 때. 서버에서 한 번 받아 알림 한 장을 만든다. */
    fun fire(ctx: Context, force: Boolean = false) {
        val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        if (!force && p.getString("nudge_day", "") == todayKey()) return
        val uid = p.getString("user_id", "") ?: ""
        if (uid.isBlank()) return
        if (Auth.tok.isNullOrBlank()) Auth.load(p)
        val o = try {
            val c = (URL("${Endpoint.base}/api/nudge/$uid" + if (force) "?weekly=1" else "").openConnection().apply {
                Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
            } as HttpURLConnection).apply { connectTimeout = 15000; readTimeout = 20000 }
            val t = c.inputStream.bufferedReader().readText(); c.disconnect(); JSONObject(t)
        } catch (e: Exception) { return }
        p.edit().putString("nudge_day", todayKey()).apply()

        val lines = mutableListOf<String>()
        var title = ""
        val cf = o.optInt("callfee"); val tl = o.optInt("toll"); val z = o.optInt("zero")
        val empties = listOfNotNull(
            if (cf > 0) "🚕 호출료 ${cf}건" else null,
            if (tl > 0) "🛣️ 통행료 ${tl}건" else null,
            if (z > 0) "🧾 0원 운행 ${z}건" else null)
        if (empties.isNotEmpty()) {
            title = "비어 있는 금액이 있어요"
            lines += empties.joinToString(" · ") + " — 눌러서 넣으면 매출에 바로 들어가요"
        }
        o.optJSONObject("weekly")?.let { w ->
            val total = w.optLong("total"); val prev = w.optLong("prev")
            if (total > 0) {
                val man = String.format("%,d", total)
                val diff = if (prev >= 50000) {
                    val pct = Math.round((total - prev) * 100.0 / prev)
                    " · 전주 대비 ${if (pct >= 0) "+" else ""}$pct%"
                } else ""
                val best = if (w.optString("bestDay", "").isNotBlank() && w.optLong("bestAmt") > 0)
                    "\n가장 좋았던 날 ${w.optString("bestDay")} · ${String.format("%,d", w.optLong("bestAmt"))}원" else ""
                lines.add(0, "📊 지난주 ${man}원 · 운행 ${w.optInt("trips")}건 · ${w.optInt("days")}일$diff$best")
                title = if (title.isEmpty()) "지난주 성적표" else "지난주 성적표 · $title"
            }
        }
        if (lines.isEmpty()) return
        notify(ctx, title, lines.joinToString("\n"))
    }

    private fun notify(ctx: Context, title: String, body: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                nm.createNotificationChannel(NotificationChannel(CH, "아침 알림(빈 금액·주간 성적)", NotificationManager.IMPORTANCE_DEFAULT))
            val pi = try {
                PendingIntent.getActivity(ctx, NID, ctx.packageManager.getLaunchIntentForPackage(ctx.packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            } catch (e: Exception) { null }
            val first = body.substringBefore('\n')
            val n = Notification.Builder(ctx, CH)
                .setContentTitle(title).setContentText(first)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .apply { if (pi != null) setContentIntent(pi) }
                .build()
            nm.notify(NID, n)
        } catch (e: Exception) {}
    }
}

class DailyNudgeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val r = goAsync()
        Thread {
            try {
                DailyNudge.fire(ctx, intent.getBooleanExtra("force", false))
            } finally {
                DailyNudge.arm(ctx)   // 다음 날 다시
                r.finish()
            }
        }.start()
    }
}
