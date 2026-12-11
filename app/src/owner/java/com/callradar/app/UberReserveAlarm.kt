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
    /* [2026-12-09 대표] 30km 로는 고양(30.9km) 같은 비공항 장거리에도 우버가 열렸다. 서울·경기 → 인천공항은
     *  보통 40km·45분을 넘는다. 도착지를 모를 땐 둘 다 넘을 때만 확인하러 연다. */
    private const val LONG_KM = 40.0
    private const val LONG_MIN = 45
    private const val CH_QUIET = "callradar_uber_reserve_quiet"
    @Volatile private var lastKey = ""
    /* 지금 맨 앞 앱(접근성이 창 전환 때 채운다). 우버를 이미 쓰고 있으면 화면을 바꾸지 않는다. */
    @Volatile var fgPkg = ""
    @Volatile var fgAt = 0L
    @Volatile private var lastUberPi: PendingIntent? = null
    @Volatile private var lastAt = 0L
    /* 장거리 예약 알림 직후 이 시각까지 접근성이 우버 예약 카드의 도착지를 본다. */
    @Volatile var airportCheckUntil = 0L
    @Volatile var lastAlarmAt = 0L
    /** [2026-12-10] 자동 이동(기회 탭→예약 필터)을 켜는 시각. 모든 예약 알림이 아니라 공항·장거리 후보일 때만 켠다. */
    @Volatile var navArmAt = 0L
    @Volatile var lastNotifKm = 0.0   // 마지막으로 예약 알람이 처리된 시각(못 찾은 카드 로그용)
    @Volatile private var lastCardKey = ""

    /** 접근성이 우버 예약 목록에서 인천공항행 카드를 찾았을 때. 같은 카드는 한 번만 울린다. */
    fun airportCardSeen(ctx: Context, cardText: String) {
        val k = cardText.take(80)
        if (k == lastCardKey) return
        lastCardKey = k; airportCheckUntil = 0L
        ring(ctx, "✈️ 인천공항 예약 — 지금 수락하세요", cardText.replace(" | ", " · ").take(200), true)
    }

    fun isOwner(ctx: Context): Boolean =
        ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") == "1"

    /** CallCaptureService 에서 우버 알림마다 부른다. 처리했으면 true. */
    fun onUberNotif(ctx: Context, title: String, text: String, uberIntent: PendingIntent? = null): Boolean {
        // [2026-12-09] 대표 개인 빌드에서만. 같은 계정으로 로그인한 보조폰(스토어 빌드)에서 울리고 우버가 열리던 것을 막는다.
        if (!Owner.ON) return false
        if (!isOwner(ctx)) return false
        val full = "$title\n$text"
        if (!full.contains("예약") && !full.contains("Reserv", true) && !full.contains("Scheduled", true)) return false
        if (full.contains("예약 운행이 있습니다") || full.contains("(광고)") || full.contains("(Ad)")) return false
        val key = full.take(120)
        val now = System.currentTimeMillis()
        if (key == lastKey && now - lastAt < 60_000L) return true      // 같은 알림 재게시는 한 번만
        lastKey = key; lastAt = now; lastAlarmAt = now
        /* [2026-12-08 대표] "장거리 알람 다 할 필요 없어. 인천공항만."
         *  우버 예약 요청 알림엔 도착지가 없고 거리(km)만 있다. 그래서 두 단계로 가른다.
         *   ① 알림 글자에 인천공항이 보이면 → 바로 알람(김포는 제외).
         *   ② 30km 이상인데 도착지를 모르면 → 소리 없이 우버 예약 목록을 열어 접근성이 카드 도착지를 읽는다.
         *      인천공항 카드가 있을 때만 알람(airportCardSeen). 아니면 아무 일도 없다.
         *      화면이 켜져 있고 다른 앱을 쓰는 중이면 화면을 빼앗지 않고 조용한 알림만 남긴다.
         *   ③ 30km 미만 · 거리 모름 → 아무것도 안 한다. */
        val airport = !full.contains("김포") && !full.contains("GMP", true) &&
            Regex("인천공항|인천국제공항|ICN|Incheon|영종", RegexOption.IGNORE_CASE).containsMatchIn(full)
        val km = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*km", RegexOption.IGNORE_CASE).find(full)?.groupValues?.get(1)?.toDoubleOrNull()
        lastNotifKm = km ?: 0.0
        val mins = Regex("([0-9]{2,3})\\s*분").find(full)?.groupValues?.get(1)?.toIntOrNull()
        val body = listOf(title, text).filter { it.isNotBlank() }.joinToString(" · ")
        lastUberPi = uberIntent
        val uberOnTop = fgPkg == UBER_PKG && now - fgAt < 10 * 60_000L
        /* [2026-12-08 대표] "10분 지나면 폰 화면이 잠겨버린다." 보안 잠금이 걸려 있으면 우버 화면이 잠금 위로
         *  못 떠서 자동 수락이 불가능하다. 그땐 조용히 넘기지 말고 크게 울려 잠금만 풀게 한다. */
        val locked = try { (ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked } catch (e: Exception) { false }
        val autoOn = Owner.ON && !locked &&
            ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getBoolean("owner_auto_accept", false)
        val lockNote = if (locked && Owner.ON) " — 잠금 풀면 자동 수락" else null
        when {
            airport -> {
                airportCheckUntil = now + 120_000L; navArmAt = now
                ring(ctx, "✈️ 인천공항 예약 요청" + (lockNote ?: if (autoOn) " — 자동 수락 시도" else if (uberOnTop) " — 눌러서 예약 보기" else " — 지금 우버 열기"), body, !autoOn)
                if (autoOn) wake(ctx)
                if (!uberOnTop || autoOn) openUber(ctx, uberIntent)
            }
            /* ★ [2026-12-11 대표] "알림에서 40키로 이상 띄워봐. 카드는 내가 확인하고 수락할 때 울렸어."
             *  카드를 읽은 뒤에야 울리던 방식은, 기사가 이미 우버를 열어 보고 있을 때만 울려서 쓸모가 없었다.
             *  예약 알림엔 목적지가 없지만 40km 이상이면 **그 자리에서** 크게 울리고 팝업으로 띄운다.
             *  공항 여부는 카드가 보이면 다시 '✈️ 인천공항'으로 확인 알람이 한 번 더 온다. (분 조건은 뺐다) */
            km != null && km >= LONG_KM -> {
                airportCheckUntil = now + 120_000L; navArmAt = now
                val screenOn = try { (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (e: Exception) { true }
                val minsTxt = if (mins != null) " · ${mins}분" else ""
                ring(ctx, "🛣️ 장거리 예약 ${km.toInt()}km$minsTxt" + (lockNote ?: if (uberOnTop) " — 눌러서 확인" else " — 공항행인지 확인"), body, true)
                when {
                    uberOnTop -> {}                                   // 이미 우버 화면 — 접근성이 바로 읽는다
                    locked -> { airportCheckUntil = now + 10 * 60_000L; wake(ctx); openUber(ctx, uberIntent) }
                    !screenOn || autoOn -> { wake(ctx); openUber(ctx, uberIntent) }
                    else -> {}                                        // 다른 앱 사용 중 — 화면은 안 빼앗고 소리·팝업으로만
                }
            }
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
    /** 자동 수락이 된 뒤 남기는 알림(반복 소리 없음). 자다 깨서 무슨 예약을 잡았는지 바로 보이게. */
    fun accepted(ctx: Context, title: String, body: String) {
        try { ring(ctx, title, body.take(200), false) } catch (e: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun wake(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "callradar:autoaccept")
                .acquire(30_000L)
        } catch (e: Exception) {}
    }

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
