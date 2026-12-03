package com.callradar.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 귀로 알림 — 결제가 끝난 순간, 거점 밖이면 모든 앱 위에 카드를 잠깐 띄운다.
 *
 *  ── 왜 이 시점인가 ────────────────────────────────────────────
 *  대표 지시: "서울 기사가 수원, 안산 이런 데 갔을 때 결제가 다 끝나면 귀로를 알려주는 거지."
 *  경계를 넘는 순간이 아니라 **운행이 끝난 순간**이다. 기사가 '이제 뭐 하지'를
 *  결정하는 건 손님 내려주고 나서다. 그 전에 띄우면 운전 중 방해일 뿐이다.
 *
 *  ── 왜 카카오·우버 위에 뜨는가 ───────────────────────────────
 *  TYPE_APPLICATION_OVERLAY 다. FloatingTripService 의 운행 배지가 이미 같은 방식으로
 *  택시앱 위에 떠 있으므로 권한(다른 앱 위에 그리기)도 이미 받아둔 상태다.
 *
 *  ── 반드시 지킬 것 두 가지 ───────────────────────────────────
 *  ① FLAG_NOT_TOUCHABLE. 손가락이 그냥 통과해야 한다.
 *     2026-11-13 제보: 운행 배지가 택시앱 완료 화면 버튼을 덮어 그 아래 터치를 가로챘다.
 *     "결제수단을 고르려 해도 안 눌려서 무조건 완료부터 누르고 기록 들어가서 고쳐야 한다."
 *     같은 사고를 두 번 내지 않는다. 이 카드는 보여주기만 하고 아무것도 받지 않는다.
 *  ② 결제 화면이 걷히기를 기다린다(SHOW_DELAY_MS).
 *     안드로이드는 결제·보안 화면 위에 오버레이를 그리지 못하게 막는다.
 *     결제가 끝나는 그 순간 addView 하면 그려지지 않고 그냥 사라진다.
 *
 *  ── 안 띄우는 경우 ──────────────────────────────────────────
 *  · 표시 시간이 0(끔)  · 거점 미등록  · 오버레이 권한 없음
 *  · 거점 안에서 끝난 운행(= 귀로가 아니다. 서울에서 서울 콜은 그냥 콜이다)
 *  · 서버가 귀로 비율을 못 낸 경우(표본 8건 미만)
 *    → **"모름"을 5초 띄우지 않는다.** 숫자 모양만 갖춘 추측이 제일 위험하다는
 *      원칙을 화면에서도 지킨다. 향남 같은 데이터 사막에서는 아예 안 뜬다.
 */
object HomewardAlert {

    private const val TAG = "CallRadar"
    private const val PREFS = "callradar_prefs"
    /** 표시 시간(초). 0이면 끔. 기본 5초. */
    const val KEY_SEC = "homeward_popup_sec"
    const val DEFAULT_SEC = 5

    /** 결제 화면이 걷히기를 기다리는 시간. 이것 없이는 그려지지 않는다. */
    private const val SHOW_DELAY_MS = 1500L
    /** 같은 운행에 두 번 뜨지 않게 + 연속 시외 운행에 매번 뜨지 않게 */
    private const val COOLDOWN_MS = 3 * 60_000L

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var lastShownAt = 0L
    private var view: View? = null
    private var wm: WindowManager? = null

    fun secOf(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SEC, DEFAULT_SEC)

    fun setSec(ctx: Context, sec: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_SEC, sec).apply()
    }

    /**
     * 운행 마감 직후 호출. 자체 스레드에서 돈다 — 마감 경로를 붙잡지 않는다.
     * @param destName 하차 동네 이름. 비어 있으면 띄우지 않는다(어디서 내렸는지 모르는 상태).
     */
    fun onTripEnd(ctx: Context, destLat: Double, destLng: Double, destName: String?) {
        val sec = secOf(ctx)
        if (sec <= 0) return
        if (destName.isNullOrBlank()) return
        if (destLat == 0.0 && destLng == 0.0) return
        val home = HomeBase.city(ctx)
        if (home.isBlank()) return
        if (!canOverlay(ctx)) return
        val now = System.currentTimeMillis()
        if (now - lastShownAt < COOLDOWN_MS) return

        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uid = prefs.getString("user_id", "") ?: ""
        if (uid.isBlank()) return

        Thread {
            try {
                val dest = java.net.URLEncoder.encode(destName.trim().split(" ")[0], "UTF-8")
                val url = "${Endpoint.base}/api/return-outlook/$uid" +
                        "?dest=$dest&lat=$destLat&lng=$destLng&src=popup"
                val conn = (URL(url).openConnection().apply {
                    Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }
                val txt = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val j = JSONObject(txt)
                if (j.optBoolean("locked", false)) {
                    Log.d(TAG, "귀로알림 건너뜀 — 잠김(${j.optString("reason", "contribution")})")
                    return@Thread
                }
                if (!j.optBoolean("isOut", false)) return@Thread      // 거점 안 → 귀로가 아니다
                val hw = j.optJSONObject("homeward") ?: return@Thread
                /* [2026-11-16] 예전엔 여기 비율이 없으면 **그냥 입을 닫았다.**
                 *  그런데 비율이 없는 곳(표본 8건 미만)이야말로 처음 가본 동네고, 기사가
                 *  "그럼 어디로 가냐"를 제일 알고 싶은 자리다. 용인 삼가동이 정확히 그랬다.
                 *  이제는 **순위가 하나라도 있으면 띄운다.** 여기 비율은 모르면 안 쓰면 된다.
                 *  둘 다 없을 때만 침묵한다 — 그때는 정말로 해줄 말이 없다. */
                val ratio = if (hw.isNull("ratio")) -1.0 else hw.optDouble("ratio", -1.0)
                /* ★ [2026-11-30 대표 지적] 표본이 얇아 비율을 못 내도 **건수는 사실이다.**
                 *  "4건 중 1건"을 보여준다 — 적다는 사실 자체가 "여기는 서울행이 거의 없다"는 정보다. */
                val hSample = hw.optInt("sample", 0)
                val hCount = hw.optInt("count", 0)
                val city = hw.optString("homeCity", home)
                val place = j.optString("dest", destName)

                /* [2026-11-15] 1·2·3순위. 비율 하나만 보면 "지금 어디로 가야 하나"에
                 *  답이 안 된다. 순위가 비면(데이터 사막) 비율만 보여준다. */
                val ranks = mutableListOf<Rank>()
                hw.optJSONArray("top")?.let { arr ->
                    for (i in 0 until minOf(arr.length(), 3)) {
                        val o = arr.optJSONObject(i) ?: continue
                        ranks.add(Rank(
                            o.optString("name", ""), o.optDouble("ratio", 0.0),
                            o.optInt("fare", 0), o.optDouble("km", -1.0),
                            o.optInt("count", 0), o.optInt("sample", 0)))
                    }
                }
                /* 기록이 **한 건도** 없고 순위도 없을 때만 침묵한다. 전에는 비율이 없으면
                 *  (표본 8건 미만) 그냥 닫았는데, 그 동네가 바로 기사가 제일 막막한 곳이었다. */
                if (ratio < 0 && hSample == 0 && ranks.isEmpty()) return@Thread
                ui.post { show(ctx, city, place, ratio, ranks, sec, hSample, hCount) }
            } catch (e: Exception) {
                Log.d(TAG, "귀로알림 실패: ${e.message}")
            }
        }.start()
    }

    private fun canOverlay(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(ctx) else true
    } catch (e: Exception) { false }

    /** 거점행 순위 한 줄. */
    /* sample·count 를 같이 들고 다닌다 — 표본을 숨기면 3건짜리 100% 가 진짜처럼 보인다. */
    data class Rank(val name: String, val ratio: Double, val fare: Int, val km: Double,
                    val count: Int = 0, val sample: Int = 0)

    private fun show(ctx: Context, city: String, place: String,
                     ratio: Double, ranks: List<Rank>, sec: Int,
                     hSample: Int = 0, hCount: Int = 0) {
        // 조회하는 사이 기사가 다른 결제 화면(우버 미터 입력 등)으로 들어갔으면 다시 기다린다.
        if (onPaymentScreen()) { whenPaymentGone(0L) { show(ctx, city, place, ratio, ranks, sec, hSample, hCount) }; return }
        hide()   // 겹쳐 뜨지 않게
        try {
            val d = ctx.resources.displayMetrics.density
            /* 대표 지시 크기: 가로 5cm · 세로 3cm.
             *  안드로이드 dp 는 160dp = 1인치이므로 1cm = 160/2.54 ≒ 63dp.
             *  5cm ≒ 315dp(보통 폰 가로폭의 약 77%), 3cm ≒ 190dp.
             *
             *  [2026-11-15] 순위 3줄이 들어가면서 높이를 고정에서 **최소 190dp**로 바꿨다.
             *  3cm 는 바닥이고, 순위가 있으면 그만큼 늘어난다. 글자가 잘리는 것보다 낫다. */
            val wPx = (315 * d).toInt()
            val minH = (190 * d).toInt()

            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = minH
                setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 20 * d
                    setColor(Color.parseColor("#F2101828"))
                    setStroke((2 * d).toInt(), Color.parseColor("#F59E0B"))
                }
            }
            box.addView(TextView(ctx).apply {
                /* [2026-11-16] "서울로 가는 콜" → "복귀 콜 · 서울".
                 *  대표 지적: "서울 기사한테나 서울 가는 꼴이지. 그냥 복귀 콜로 하자."
                 *  맞다. 기사들이 쓰는 말은 '복귀'다. 거점 이름은 뒤에 붙여 둔다 —
                 *  수원 기사는 '복귀 콜 · 수원'이 떠야 어디로 가는 건지가 분명하다. */
                text = "🏠 복귀 콜 · $city"
                setTextColor(Color.parseColor("#F59E0B"))
                textSize = 15f
                gravity = Gravity.CENTER
            })
            if (ranks.isEmpty()) {
                // 순위를 못 냈다(주변 20km에 표본 3건 넘는 동네가 없다) → 여기 숫자만.
                box.addView(TextView(ctx).apply {
                    /* ★ 비율을 못 내면 건수를 크게 쓴다. '0%' 나 빈 칸보다 "4건중1" 이 정확하다. */
                    text = if (ratio >= 0) "${trimRatio(ratio)}%" else "${hSample}건중 ${hCount}"
                    setTextColor(if (ratio >= 0) Color.WHITE else Color.parseColor("#FCD34D"))
                    textSize = if (ratio >= 0) 34f else 26f
                    gravity = Gravity.CENTER
                    setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
                })
                box.addView(TextView(ctx).apply {
                    text = if (ratio >= 0) "$place · 주변 추천할 데이터 없음"
                           else "$place · 표본이 적어 비율은 못 냅니다"
                    setTextColor(Color.parseColor("#9CA3AF"))
                    textSize = 12f
                    gravity = Gravity.CENTER
                })
            } else {
                val medals = listOf("①", "②", "③")
                ranks.forEachIndexed { i, r ->
                    box.addView(TextView(ctx).apply {
                        val f = if (r.fare > 0) "  " + man(r.fare) else ""
                        /* ★ [2026-11-30 대표 실측] 콜이 뜨는 범위는 5km, 10km 는 희박.
                         *  5km 를 넘으면 km 뒤에 ? 를 붙여 "먼 쪽"임을 알린다. */
                        val k = if (r.km >= 0) "  " + trimRatio(r.km) + "km" + (if (r.km > 5) "?" else "") else ""
                        /* ★ 표본 8건 미만은 비율 대신 건수. 3건 중 3건을 '100%' 로 띄우면
                         *  기사가 그 숫자를 믿고 20km 를 간다. 같은 사실을 거짓말 안 되는 모양으로. */
                        val num = if (r.sample >= 8) trimRatio(r.ratio) + "%"
                                  else r.sample.toString() + "건중" + r.count
                        text = medals.getOrElse(i) { "·" } + " " + r.name +
                                "   " + num + f + k
                        setTextColor(if (i == 0) Color.WHITE else Color.parseColor("#D1D5DB"))
                        textSize = if (i == 0) 18f else 15f
                        gravity = Gravity.CENTER
                        setPadding(0, (if (i == 0) 8 else 3).times(d).toInt(), 0, (3 * d).toInt())
                    })
                }
                box.addView(TextView(ctx).apply {
                    // 여기 비율을 모르면(표본 부족) 아는 척하지 않는다. 자리 이름만 적는다.
                    text = if (ratio >= 0) "여기($place) ${trimRatio(ratio)}%"
                           else if (hSample > 0) "여기($place) ${hSample}건중 ${hCount}"
                           else "여기($place) 기록 없음"
                    setTextColor(Color.parseColor("#9CA3AF"))
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setPadding(0, (6 * d).toInt(), 0, 0)
                })
            }

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

            val lp = WindowManager.LayoutParams(
                wPx, WindowManager.LayoutParams.WRAP_CONTENT, type,
                /* ★ NOT_TOUCHABLE 이 핵심이다. 이 카드는 터치를 하나도 받지 않는다.
                 *   아래에 깔린 카카오·우버 버튼이 그대로 눌려야 한다. */
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (90 * d).toInt()   // 상태바·택시앱 상단 UI를 피한다
            }

            val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            manager.addView(box, lp)
            wm = manager; view = box
            lastShownAt = System.currentTimeMillis()
            ui.postDelayed({ hide() }, sec * 1000L)
        } catch (e: Exception) {
            Log.d(TAG, "귀로알림 표시 실패: ${e.message}")
        }
    }

    private fun hide() {
        try { view?.let { v -> wm?.removeView(v) } } catch (e: Exception) {}
        view = null
    }

    /** 13.0 → "13", 13.5 → "13.5" */
    private fun trimRatio(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format("%.1f", v)

    /** 54000 → "5.4만" */
    private fun man(won: Int): String {
        val m = won / 10000.0
        return if (m >= 10) "${Math.round(m)}만" else String.format("%.1f만", m)
    }

    /** [확인용] 서버를 타지 않고 가짜 값으로 카드만 띄운다. TestPopupReceiver 에서 부른다. */
    fun showForTest(ctx: Context, sec: Int) {
        lastScreen = ""   // 미리보기는 지금 화면과 무관하게 바로 띄운다
        /* 릴리스 빌드는 R8 이 Log.d 를 지운다 — 실패해도 로그가 한 줄도 안 남는다.
         *  확인용 경로에서는 **화면에 토스트로** 띄운다. 아무 일도 안 일어나는 게 제일 나쁘다. */
        fun say(m: String) = ui.post {
            try { android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_LONG).show() } catch (e: Exception) {}
        }
        if (!canOverlay(ctx)) { say("복귀콜: 다른 앱 위에 그리기 권한이 없어요"); return }
        val home = HomeBase.city(ctx).ifBlank { "서울" }
        ui.post {
            try {
                show(ctx, home, "삼가동", 18.0, listOf(
                    Rank("기흥동", 38.0, 41000, 9.0),
                    Rank("영통동", 31.0, 38000, 14.0),
                    Rank("수지동", 27.0, 44000, 12.0),
                ), sec)
                if (view == null) say("복귀콜: 카드를 못 붙였어요")
            } catch (e: Exception) { say("복귀콜 실패: ${e.javaClass.simpleName} ${e.message}") }
        }
    }

    /* ★★ [2026-12-03 개인택시(서울) 제보] "금액을 확인하기 직전에 2~3초간 떠서 운행요금 금액이 안 보인다."
     *  1.5초를 기다리는 걸로는 부족했다. 카카오 직접결제 운행은 **'직접결제 하셨나요? 미터기 요금'
     *  화면이 뜰 때 마감**되므로, 1.5초 뒤면 기사가 금액을 확인하는 바로 그 화면 위에 카드가 얹힌다.
     *  터치는 통과해도(NOT_TOUCHABLE) 요금 글자가 가려진다.
     *  → 시간이 아니라 **화면으로** 기다린다. 접근성이 본 마지막 택시앱 화면에 결제·요금 확인 문구가
     *    남아 있으면 띄우지 않고 기다린다. 2분이 지나도 그대로면 그 운행의 카드는 버린다. */
    @Volatile private var lastScreen = ""
    @Volatile private var lastScreenAt = 0L
    fun noteScreen(allText: String) { lastScreen = allText; lastScreenAt = System.currentTimeMillis() }
    private val PAY_MARKERS = listOf("결제하셨나요", "직접결제 하셨나요", "미터기 요금", "미터 요금만 입력", "요금 입력",
        "요금 결제 요청", "확인하고 계속하기", "수금", "입력하신 요금이 맞습니까", "결제 요청")
    fun onPaymentScreen(): Boolean { val t = lastScreen; return PAY_MARKERS.any { t.contains(it) } }
    private fun whenPaymentGone(waitedMs: Long, action: () -> Unit) {
        if (waitedMs > 120_000L) { Log.d(TAG, "귀로알림: 결제 화면이 2분 넘게 남아 이번 카드는 생략"); return }
        if (!onPaymentScreen()) { ui.postDelayed(action, 700L); return }   // 화면 전환 애니메이션 여유
        ui.postDelayed({ whenPaymentGone(waitedMs + 1000L, action) }, 1000L)
    }

    /** 운행 마감 경로에서 부르는 진입점 — 결제 화면이 걷히기를 기다린 뒤 조회한다. */
    fun schedule(ctx: Context, destLat: Double, destLng: Double, destName: String?) {
        ui.postDelayed({ whenPaymentGone(SHOW_DELAY_MS) { onTripEnd(ctx, destLat, destLng, destName) } }, SHOW_DELAY_MS)
    }
}
