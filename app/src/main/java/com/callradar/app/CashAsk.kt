package com.callradar.app

import android.content.Context
import android.content.Intent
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
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * 현금 확인 — 직접결제로 끝나 0원인 운행에 **몇 분 뒤에도 금액이 안 들어오면** 한 번 묻는다.
 *
 *  ── 왜 필요한가 (2026-12-05 대표) ─────────────────────────────
 *  "우버 그리고 카카오도 직접 결제일 경우 금액이 안 뜨잖아."
 *  직접결제는 택시앱 화면에 금액이 없다. 그래서 끝나는 순간엔 0원이 정상이다.
 *   · 미터기 **카드** 결제 → 티머니·이즐 결제 알림이 와서 서버가 그 운행에 금액을 붙인다.
 *   · **현금** → 알림도 전표도 없다. 기사가 넣는 것 말고는 길이 없다.
 *  그러니 **기다렸는데도 0원이면 현금**일 가능성이 크다. 그때만 묻는다.
 *  카드였으면 알림이 먼저 채워서 이 카드는 아예 안 뜬다 — 기사를 두 번 귀찮게 하지 않는다.
 *
 *  ── 왜 5분인가 ────────────────────────────────────────────────
 *  카드 승인 알림은 수 초~수 분 늦게 온다(정관: 이즐은 수십 분도 있다).
 *  너무 빨리 물으면 카드 손님에게도 묻고, 너무 늦으면 받은 금액을 잊는다.
 *  5분 뒤에 한 번, 30초만 띄운다. 무시하면 끝이다 — 기록 탭에서 언제든 넣을 수 있다.
 *
 *  ── 손님 앞에서 ─────────────────────────────────────────────
 *  결제 화면(우버 미터 입력 등)이 떠 있으면 그게 걷힐 때까지 기다린다(HomewardAlert 와 같은 규칙).
 */
object CashAsk {
    private const val TAG = "CashAsk"
    private const val DELAY_MS = 5 * 60 * 1000L
    private const val SHOW_MS = 30 * 1000L
    private val ui = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var view: View? = null
    private var wm: WindowManager? = null
    @Volatile private var lastPay = ""
    private fun isDirect() = lastPay == "direct" || lastPay == "cash" || lastPay.isBlank()

    fun schedule(ctx: Context, tripId: Int, platform: String) {
        if (tripId <= 0) return
        val app = ctx.applicationContext
        pending?.let { ui.removeCallbacks(it) }       // 다음 운행이 끝나면 앞 질문은 버린다(겹쳐 묻지 않는다)
        val r = Runnable { check(app, tripId, platform) }
        pending = r
        ui.postDelayed(r, DELAY_MS)
    }

    /** 검사용: 기다림·서버 조회 없이 바로 띄운다(TestPopupReceiver). */
    fun showForTest(ctx: Context, tripId: Int, platform: String) { ui.post { show(ctx, tripId, platform) } }

    private fun check(ctx: Context, tripId: Int, platform: String) {
        Thread {
            try {
                val prefs = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val uid = prefs.getString("user_id", "") ?: ""
                if (uid.isBlank()) return@Thread
                val c = (URL("${Endpoint.base}/api/trips/$uid?limit=15").openConnection().apply {
                    Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply { connectTimeout = 15000; readTimeout = 15000 }
                val body = c.inputStream.bufferedReader().readText(); c.disconnect()
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optInt("id") != tripId) continue
                    val sum = o.optInt("fare") + o.optInt("promo") + o.optInt("tip")
                    if (sum > 0) return@Thread                 // 카드 알림 등으로 이미 채워졌다 → 묻지 않는다
                    /* [2026-12-07] 자동결제 운행도 0원이면 묻는다 — 그때는 '현금'이 아니라 '금액이 비어 있다'로 묻는다. */
                    lastPay = o.optString("payment_type", "")
                    ui.post { showWhenFree(ctx, tripId, o.optString("platform", platform), 0L) }
                    return@Thread
                }
            } catch (e: Exception) { Log.d(TAG, "확인 실패: ${e.message}") }
        }.start()
    }

    private fun showWhenFree(ctx: Context, tripId: Int, platform: String, waited: Long) {
        if (HomewardAlert.onPaymentScreen() && waited < 120_000L) {
            ui.postDelayed({ showWhenFree(ctx, tripId, platform, waited + 1000L) }, 1000L); return
        }
        show(ctx, tripId, platform)
    }

    private fun canOverlay(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(ctx) else true
    } catch (e: Exception) { false }

    private fun show(ctx: Context, tripId: Int, platform: String) {
        if (!canOverlay(ctx)) return
        hide()
        try {
            val d = ctx.resources.displayMetrics.density
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 20 * d
                    setColor(Color.parseColor("#F2101828"))
                    setStroke((2 * d).toInt(), Color.parseColor("#10B981"))
                }
            }
            box.addView(TextView(ctx).apply {
                text = if (isDirect()) "💵 방금 운행, 현금으로 받으셨나요?" else "🧾 방금 운행 금액이 비어 있어요"
                setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            })
            box.addView(TextView(ctx).apply {
                text = if (isDirect()) "${platform.ifBlank { "직접결제" }} · 금액이 아직 0원이에요 (카드였으면 알림으로 자동 입력돼요)" else "${platform.ifBlank { "운행" }} · 요금을 못 읽었어요. 지금 넣으면 매출에 바로 들어가요"
                setTextColor(Color.parseColor("#9CA3AF")); textSize = 11f; gravity = Gravity.CENTER
                setPadding(0, (4 * d).toInt(), 0, (10 * d).toInt())
            })
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            fun btn(label: String, fg: String, bg: String, onTap: () -> Unit) = TextView(ctx).apply {
                text = label; setTextColor(Color.parseColor(fg)); textSize = 15f; gravity = Gravity.CENTER
                setPadding((18 * d).toInt(), (10 * d).toInt(), (18 * d).toInt(), (10 * d).toInt())
                background = GradientDrawable().apply { cornerRadius = 14 * d; setColor(Color.parseColor(bg)) }
                setOnClickListener { onTap() }
            }
            row.addView(btn("금액 입력", "#FFFFFF", "#10B981") {
                hide()
                try {
                    ctx.startActivity(Intent(ctx, QuickEntryActivity::class.java).apply {
                        putExtra("trip_id", tripId); putExtra("start_platform", platform)
                        if (isDirect()) putExtra("pay_default", "cash")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (e: Exception) { Log.d(TAG, "입력창 실패: ${e.message}") }
            })
            row.addView(View(ctx), LinearLayout.LayoutParams((12 * d).toInt(), 1))
            row.addView(btn("나중에", "#D1D5DB", "#374151") { hide() })
            box.addView(row)

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            /* 버튼을 눌러야 하므로 터치는 받는다. 다만 카드 밖 터치는 아래 앱으로 그대로 보낸다(NOT_TOUCH_MODAL). */
            val lp = WindowManager.LayoutParams(
                (315 * d).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = (90 * d).toInt() }
            val m = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            m.addView(box, lp); wm = m; view = box
            ui.postDelayed({ hide() }, SHOW_MS)
        } catch (e: Exception) { Log.d(TAG, "표시 실패: ${e.message}") }
    }

    private fun hide() {
        try { view?.let { v -> wm?.removeView(v) } } catch (e: Exception) {}
        view = null
    }
}
