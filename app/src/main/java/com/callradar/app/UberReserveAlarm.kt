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
    private const val LONG_KM = 30.0
    private const val CH_QUIET = "callradar_uber_reserve_quiet"
    @Volatile private var lastKey = ""
    /* 지금 맨 앞 앱(접근성이 창 전환 때 채운다). 우버를 이미 쓰고 있으면 화면을 바꾸지 않는다. */
    @Volatile var fgPkg = ""
    @Volatile var fgAt = 0L
    @Volatile private var lastUberPi: PendingIntent? = null
    @Volatile private var lastAt = 0L

    fun isOwner(ctx: Context): Boolean =
        ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") == "1"

    /** CallCaptureService 에서 우버 알림마다 부른다. 처리했으면 true. */
    fun onUberNotif(ctx: Context, title: String, text: String, uberIntent: PendingIntent? = null): Boolean {
        if (!isOwner(ctx)) return false
        val full = "$title\n$text"
        if (!full.contains("예약") && !full.contains("Reserv", true) && !full.contains("Scheduled", true)) return false
        if (full.contains("예약 운행이 있습니다") || full.contains("(광고)") || full.contains("(Ad)")) return false
        val key = full.take(120)
        val now = System.currentTimeMillis()
        if (key == lastKey && now - lastAt < 60_000L) return true      // 같은 알림 재게시는 한 번만
        lastKey = key; lastAt = now
        val airport = Regex("공항|Airport|인천|ICN|김포|GMP", RegexOption.IGNORE_CASE).containsMatchIn(full)
        /* [2026-12-07 대표] "장거리만 하면 된다. 일반 단거리 예약은 신경 안 써도 된다."
         *  30km 이상이거나 공항행이면 알람. 거리를 알 수 없으면 조용한 알림만 남긴다(놓치진 않게, 깨우진 않게).
         *  짧은 게 확실하면(30km 미만) 아무것도 안 한다. 원문은 어느 경우든 남겨 문구를 배운다. */
        val km = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*km", RegexOption.IGNORE_CASE).find(full)?.groupValues?.get(1)?.toDoubleOrNull()
        val body = listOf(title, text).filter { it.isNotBlank() }.joinToString(" · ")
        when {
            airport || (km != null && km >= LONG_KM) ->
{
                /* [2026-12-07 대표] "우버 사용 중에 우버가 열릴 일은 아니고, 그땐 어떻게 하지?"
                 *  우버가 이미 앞에 있으면(운행 중 길안내 등) 화면을 빼앗지 않는다 — 알람만 울린다.
                 *  알람 알림을 누르면 그 예약 화면으로 간다(우버 알림의 PendingIntent 를 그대로 단다). */
                lastUberPi = uberIntent
                val uberOnTop = fgPkg == UBER_PKG
                ring(ctx, (if (airport) "✈️ 공항 예약 요청" else "🛣️ 장거리 예약 요청 ${km?.toInt() ?: ""}km") +
                    (if (uberOnTop) " — 눌러서 예약 보기" else " — 지금 우버 열기"), body, true)
                if (!uberOnTop) openUber(ctx, uberIntent)
            }
            km == null -> ring(ctx, "📅 우버 예약 요청(거리 모름)", body, false)
            else -> {}
        }
        logRaw(ctx, title, text, airport)
        return true
    }

    private fun ring(ctx: Context, title: String, body: String, loud: Boolean = true) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (!loud) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    nm.createNotificationChannel(NotificationChannel(CH_QUIET, "우버 예약 요청 — 거리 모름(대표 전용)", NotificationManager.IMPORTANCE_DEFAULT))
                val open = ctx.packageManager.getLaunchIntentForPackage(UBER_PKG) ?: ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                val pi = PendingIntent.getActivity(ctx, NID + 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                nm.notify(NID + 1, Notification.Builder(ctx, CH_QUIET).setContentTitle(title).setContentText(body)
                    .setStyle(Notification.BigTextStyle().bigText(body)).setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentIntent(pi).setAutoCancel(true).build())
                return
            }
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
            val pi = lastUberPi ?: PendingIntent.getActivity(ctx, NID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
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

    /* [2026-12-07 대표] "알림은 1단계고, 스스로 앱을 여는 것도 가능한가? 운행 중이거나 다른 일 볼 때 못 볼 수 있으니. 소리도 나면서."
     *  우버 알림이 가진 PendingIntent(누르면 그 예약 화면으로 가는 것)를 대신 보낸다 → 예약 요청 화면이 바로 열린다.
     *  없거나 실패하면 우버 앱을 그냥 연다. 백그라운드에서 화면을 여는 건 '다른 앱 위에 표시' 권한이 있어 허용된다.
     *  안드로이드 14+ 는 보내는 쪽이 백그라운드 시작을 명시해야 한다(MODE_BACKGROUND_ACTIVITY_START_ALLOWED).
     *  수락은 누르지 않는다 — 열어주기까지만. */
    private fun openUber(ctx: Context, pi: PendingIntent?) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            var ok = false
            if (pi != null) try {
                val opts = if (Build.VERSION.SDK_INT >= 34) android.app.ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle() else null
                if (opts != null) pi.send(ctx, 0, null, null, null, null, opts) else pi.send()
                ok = true
            } catch (e: Exception) {}
            if (!ok) try {
                ctx.packageManager.getLaunchIntentForPackage(UBER_PKG)?.let {
                    it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(it)
                }
            } catch (e: Exception) {}
        }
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

    /** 시연용(더보기 '예약 알람 시연') — 알람을 울리고 3초 뒤 우버를 연다. 실제 상황과 같은 순서. */
    fun demo(ctx: Context) {
        val app = ctx.applicationContext
        lastUberPi = null
        ring(app, "✈️ 공항 예약 요청 — 지금 우버 열기", "[시연] 내일 오전 5:30 · 인천공항 · 58km · 미터기 요금 + 9725 KRW")
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ openUber(app, null) }, 3000L)
    }

    /** 검사용(TestPopupReceiver TEST_UBER_OFFER) — 실제로 울리는지 본다. 원문 로그는 남기지 않는다. */
    fun test(ctx: Context) { ring(ctx, "✈️ 공항 예약 요청 — 지금 우버 열기", "[시험] 내일 오전 5:30 · Uber Taxi Airport · 미터기 요금 + 9725 KRW"); openUber(ctx, null) }
}
