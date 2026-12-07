package com.callradar.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 우버 새 예약 요청 → 놓치지 않게 알람처럼 울린다. **대표 계정(user 1) 전용.** (2026-12-07 대표)
 *
 *  "우버 알람을 내가 놓칠 수 있잖아. 콜레이더가 감지해서 공항콜은 빨리 예약하라고 하는 건 어때? 나한테만."
 *
 *  ▸ 우버 알림 중 '예약'이 든 것을 잡는다. 단 이미 수락한 예약의 리마인더("…에 예약 운행이 있습니다")와
 *    광고는 뺀다 — 그건 새 요청이 아니다.
 *  ▸ 확인할 때까지 소리가 반복된다(FLAG_INSISTENT). 누르면 우버 기사 앱이 바로 열린다.
 *  ▸ '공항/Airport'가 보이면 ✈️ 로 강조한다. 새 요청 알림의 정확한 문구는 아직 모른다 —
 *    그래서 원문을 debug_logs(UBER_NOTIF_RAW)로 남겨 며칠 보고 조건을 좁힌다.
 *  ▸ **수락은 대신 누르지 않는다.** 알려주기까지만 — 자동 수락은 우버 정책상 계정 위험이다.
 */
object UberReserveAlarm {
    private const val CH = "callradar_uber_reserve_offer"
    private const val NID = 4400
    private const val UBER_PKG = "com.ubercab.driver"
    @Volatile private var lastKey = ""
    @Volatile private var lastAt = 0L

    fun isOwner(ctx: Context): Boolean =
        ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") == "1"

    /** CallCaptureService 에서 우버 알림마다 부른다. 처리했으면 true. */
    fun onUberNotif(ctx: Context, title: String, text: String): Boolean {
        if (!isOwner(ctx)) return false
        val full = "$title\n$text"
        if (!full.contains("예약") && !full.contains("Reserv", true) && !full.contains("Scheduled", true)) return false
        if (full.contains("예약 운행이 있습니다") || full.contains("(광고)") || full.contains("(Ad)")) return false
        val key = full.take(120)
        val now = System.currentTimeMillis()
        if (key == lastKey && now - lastAt < 60_000L) return true      // 같은 알림 재게시는 한 번만
        lastKey = key; lastAt = now
        val airport = Regex("공항|Airport|인천|ICN|김포|GMP", RegexOption.IGNORE_CASE).containsMatchIn(full)
        ring(ctx, if (airport) "✈️ 공항 예약 요청 — 지금 우버 열기" else "📅 우버 예약 요청 — 지금 우버 열기",
            listOf(title, text).filter { it.isNotBlank() }.joinToString(" · "))
        logRaw(ctx, title, text, airport)
        return true
    }

    private fun ring(ctx: Context, title: String, body: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CH, "우버 새 예약 요청(대표 전용)", NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true); vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
                    setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                }
                nm.createNotificationChannel(ch)
            }
            val open = ctx.packageManager.getLaunchIntentForPackage(UBER_PKG)
                ?: ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            val pi = PendingIntent.getActivity(ctx, NID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(ctx, CH)
                .setContentTitle(title).setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(pi).setAutoCancel(true)
                .build()
            n.flags = n.flags or Notification.FLAG_INSISTENT     // 확인할 때까지 소리 반복
            nm.notify(NID, n)
        } catch (e: Exception) {}
    }

    private fun logRaw(ctx: Context, title: String, text: String, airport: Boolean) {
        Thread {
            try {
                val json = JSONObject().apply {
                    put("user_id", "1"); put("event", "UBER_NOTIF_RAW")
                    put("detail", "${if (airport) "[공항] " else ""}$title | $text".take(480))
                }
                val c = (URL("${Endpoint.base}/api/debug/log").openConnection().apply {
                    Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply {
                    requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    doOutput = true; connectTimeout = 10000; readTimeout = 10000
                }
                c.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                c.responseCode; c.disconnect()
            } catch (e: Exception) {}
        }.start()
    }

    /** 검사용(TestPopupReceiver TEST_UBER_OFFER) — 실제로 울리는지 본다. 원문 로그는 남기지 않는다. */
    fun test(ctx: Context) = ring(ctx, "✈️ 공항 예약 요청 — 지금 우버 열기", "[시험] 내일 오전 5:30 · Uber Taxi Airport · 미터기 요금 + 9725 KRW")
}
