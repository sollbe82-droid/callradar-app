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
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 우버 예약 알림 — 앱을 안 열어도 알림창에서 본다.
 *
 *  ── 왜 (2026-12-06 대표) ─────────────────────────────────────
 *  "예약 잡으면 미리 생각하는 건 어때" → "알람으로 볼 수 있잖아, 앱 안 열어도."
 *  예약을 잡는 순간 앱은 시각·거리·추가요금을 다 안다. 그걸 기사에게 두 번 알린다.
 *   ① 잡은 순간:   "📅 예약 등록 · 12/7(일) 06:00 · 63km 53분 · +10,000원"
 *   ② 1시간 전:    "⏰ 1시간 뒤 예약 06:00 · 도착 예정 06:53" + 그 시각 공항 입국 예정 인원
 *  ②의 공항 숫자는 '공항행이면 내려주고 기다릴지'를 출발 전에 정하라고 붙인다.
 *  목적지를 모르니 단정하지 않는다 — "공항이면" 으로 말한다.
 *
 *  ── 재부팅 ──────────────────────────────────────────────────
 *  알람은 재부팅하면 사라진다. 그래서 예약을 prefs 에 남기고, 접근성이 다시 붙을 때
 *  (재부팅 뒤 OS 가 자동으로 붙인다) rearm() 으로 다시 건다. 지난 예약은 버린다.
 */
object ReserveAlert {
    private const val CH = "callradar_reserve"
    private const val KEY = "reserve_alerts"      // JSON 배열 [{d,t,amt,km,min}]
    private const val LEAD_MS = 60 * 60 * 1000L

    private fun kstMillis(date: String, hhmm: String): Long = try {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
            .parse("$date $hhmm")!!.time
    } catch (e: Exception) { 0L }

    private fun label(date: String, hhmm: String): String = try {
        val ms = kstMillis(date, hhmm)
        SimpleDateFormat("M/d(E) HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date(ms))
    } catch (e: Exception) { "$date $hhmm" }

    /* ★ [2026-12-07 대표 제보] "예약 확인만 했는데 예약 등록이 된다."
     *  예약 목록·상세를 **보기만 해도** 화면에 날짜·거리·추가요금이 다 뜬다. 그걸 '등록'으로 알렸다.
     *  수락한 예약에는 우버가 2시간 전 "예약 운행이 있습니다" 알림을 보낸다 — 그게 확정 신호다.
     *  그래서 화면에서 본 건 remember() 로 거리·시간만 적어두고, 확정 알림(onConfirmed)에서 알린다. */
    private const val SEEN = "reserve_seen"
    fun remember(ctx: Context, date: String, hhmm: String, km: Double?, min: Int?) {
        try {
            val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val o = try { JSONObject(p.getString(SEEN, "{}")) } catch (e: Exception) { JSONObject() }
            val now = System.currentTimeMillis()
            o.keys().asSequence().toList().forEach { k ->
                val ms = kstMillis(k.substringBefore(' '), k.substringAfter(' '))
                if (ms in 1 until now - 6 * 3600_000L) o.remove(k)
            }
            o.put("$date $hhmm", JSONObject().apply { if (km != null) put("km", km); if (min != null) put("min", min) })
            p.edit().putString(SEEN, o.toString()).apply()
        } catch (e: Exception) {}
    }
    fun onConfirmed(ctx: Context, date: String, hhmm: String, amount: Int) {
        var km: Double? = null; var min: Int? = null
        try {
            val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            JSONObject(p.getString(SEEN, "{}")).optJSONObject("$date $hhmm")?.let {
                if (it.has("km")) km = it.optDouble("km"); if (it.has("min")) min = it.optInt("min")
            }
        } catch (e: Exception) {}
        onCaptured(ctx, date, hhmm, amount, km, min)
    }

    /** 예약 화면을 읽은 순간. 같은 예약을 여러 번 읽어도 알림은 한 번. */
    fun onCaptured(ctx: Context, date: String, hhmm: String, amount: Int, km: Double?, min: Int?) {
        val at = kstMillis(date, hhmm)
        if (at <= System.currentTimeMillis()) return
        val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val arr = try { JSONArray(p.getString(KEY, "[]")) } catch (e: Exception) { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("d") == date && o.optString("t") == hhmm) return      // 이미 알렸다
        }
        val o = JSONObject().apply { put("d", date); put("t", hhmm); put("amt", amount); put("c", 1); if (km != null) put("km", km); if (min != null) put("min", min) }
        arr.put(o)
        p.edit().putString(KEY, prune(arr).toString()).apply()
        notifyNow(ctx, 4100 + (at / 60000 % 1000).toInt(), "📅 예약 확정 · ${label(date, hhmm)}",
            "${distText(km, min)}추가요금 +${String.format("%,d", amount)}원 · 1시간 전에 다시 알려드려요")
        arm(ctx, o)
    }

    /** 접근성 재연결(재부팅 포함) 때 남은 예약 알람을 다시 건다. */
    fun rearm(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val arr = prune(try { JSONArray(p.getString(KEY, "[]")) } catch (e: Exception) { JSONArray() })
            p.edit().putString(KEY, arr.toString()).apply()
            // [2026-12-07] 확정 표시("c")가 없는 건 예전 빌드가 '보기만 한 예약'으로 건 것 — 다시 걸지 않는다
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { if (it.optInt("c") == 1) arm(ctx, it) else cancel(ctx, it) }
        } catch (e: Exception) {}
    }

    private fun prune(arr: JSONArray): JSONArray {
        val out = JSONArray(); val now = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (kstMillis(o.optString("d"), o.optString("t")) > now) out.put(o)
        }
        return out
    }

    private fun distText(km: Double?, min: Int?): String =
        if (km != null && min != null) "${km}km · 약 ${min}분 · " else if (km != null) "${km}km · " else ""

    private fun cancel(ctx: Context, o: JSONObject) {
        try {
            val at = kstMillis(o.optString("d"), o.optString("t")) - LEAD_MS
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(ctx, (at / 60000 % 100000).toInt(), Intent(ctx, ReserveAlertReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
            if (pi != null) am.cancel(pi)
        } catch (e: Exception) {}
    }

    private fun arm(ctx: Context, o: JSONObject) {
        try {
            val at = kstMillis(o.optString("d"), o.optString("t")) - LEAD_MS
            if (at <= System.currentTimeMillis()) return
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val i = Intent(ctx, ReserveAlertReceiver::class.java).apply { putExtra("json", o.toString()) }
            val pi = PendingIntent.getBroadcast(ctx, (at / 60000 % 100000).toInt(), i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // 정확 알람 권한이 없으면 느슨한 알람 — 몇 분 늦어도 1시간 전 알림의 뜻은 산다.
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: Exception) {}
    }

    /** 1시간 전 알림. 그 시각 공항 입국 예정 인원(승객예고)을 붙여본다 — 못 받으면 빼고 보낸다. */
    fun fireLead(ctx: Context, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        if (o.optInt("c") != 1 && !o.optBoolean("test")) return   // [2026-12-07] 예전 빌드가 '보기만 한 예약'에 건 알람은 울리지 않는다
        val d = o.optString("d"); val t = o.optString("t")
        val km = if (o.has("km")) o.optDouble("km") else null
        val min = if (o.has("min")) o.optInt("min") else null
        val startMs = kstMillis(d, t)
        val arriveMs = if (min != null) startMs + min * 60000L else 0L
        val fmt = SimpleDateFormat("HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
        var air = ""
        if (arriveMs > 0 && (km ?: 0.0) >= 30.0) {
            try {
                val c = (URL("${Endpoint.base}/api/airport/passengers").openConnection() as HttpURLConnection)
                    .apply { connectTimeout = 8000; readTimeout = 8000 }
                val arr = JSONArray(c.inputStream.bufferedReader().readText()); c.disconnect()
                val h = SimpleDateFormat("H", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date(arriveMs)).toInt()
                for (i in 0 until arr.length()) {
                    val x = arr.getJSONObject(i)
                    if (x.optInt("hour", -1) == h) {
                        air = "\n공항행이면 ${h}시대 입국 예정 T1 ${String.format("%,d", x.optInt("t1"))}명 · T2 ${String.format("%,d", x.optInt("t2"))}명"
                        break
                    }
                }
            } catch (e: Exception) {}
        }
        val arrive = if (arriveMs > 0) " · 도착 예정 ${fmt.format(java.util.Date(arriveMs))}" else ""
        notifyNow(ctx, 4100 + (startMs / 60000 % 1000).toInt(), "⏰ 1시간 뒤 예약 ${fmt.format(java.util.Date(startMs))}",
            "${distText(km, min)}추가요금 +${String.format("%,d", o.optInt("amt"))}원$arrive$air")
    }

    private fun notifyNow(ctx: Context, id: Int, title: String, body: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                nm.createNotificationChannel(NotificationChannel(CH, "우버 예약 알림", NotificationManager.IMPORTANCE_HIGH))
            val pi = try {
                PendingIntent.getActivity(ctx, 0, ctx.packageManager.getLaunchIntentForPackage(ctx.packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            } catch (e: Exception) { null }
            val n = Notification.Builder(ctx, CH)
                .setContentTitle(title).setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setAutoCancel(true)
                .apply { if (pi != null) setContentIntent(pi) }
                .build()
            nm.notify(id, n)
        } catch (e: Exception) {}
    }

    /** 검사용 — 지금 바로 두 알림을 띄워 본다(TestPopupReceiver). */
    fun test(ctx: Context) {
        val o = JSONObject().apply { put("d", "2026-12-07"); put("t", "06:00"); put("amt", 10000); put("km", 63.0); put("min", 53); put("test", true) }
        notifyNow(ctx, 4999, "📅 예약 확정 · ${label("2026-12-07", "06:00")}", "${distText(63.0, 53)}추가요금 +10,000원 · 1시간 전에 다시 알려드려요")
        Thread { fireLead(ctx, o.toString()) }.start()
    }
}

class ReserveAlertReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        val json = intent?.getStringExtra("json") ?: return
        val pr = goAsync()
        Thread { try { ReserveAlert.fireLead(ctx.applicationContext, json) } finally { pr.finish() } }.start()
    }
}
