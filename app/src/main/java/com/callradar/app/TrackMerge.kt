package com.callradar.app

import android.content.Context
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * 투폰 궤적 합치기 — 서버의 운행 구간으로 내 궤적을 다시 칠한다.
 *
 *  ── 왜 ─────────────────────────────────────────────────────────
 *  유저 제보: "투폰 사용하면서 카카오·우버 두 앱 콜을 따로 잡는데, 폰 연동해놔도
 *  운행 궤적 보면 회색이에요. 혹시 이거 합치는 방법 있을까요."
 *
 *  실차(loaded) 판정은 **그 폰의 접근성 이벤트**로만 한다. 카카오폰은 우버 운행을 모르고,
 *  우버폰은 카카오 운행을 모른다. 그래서 상대 폰이 손님을 태우고 가는 동안
 *  내 폰은 같은 길을 **공차로** 적는다. 궤적은 폰에 저장되므로(3.3.0) 두 폰이 각자
 *  반쪽짜리 그림을 갖게 되고, 실차거리·실차율도 실제보다 낮게 나온다.
 *
 *  ── 어떻게 ────────────────────────────────────────────────────
 *  폰끼리 연결할 필요가 없다. **서버가 이미 둘 다 안다** — 두 폰이 같은 계정으로 올리기
 *  때문이다. 그래서 그날 운행 목록을 받아와 (시작~종료) 구간에 드는 점을 실차로 칠한다.
 *
 *  ── 원칙 ──────────────────────────────────────────────────────
 *  · 실차를 **켜기만 한다.** 끄지 않는다 — 내 폰이 직접 본 실차가 더 확실한데,
 *    서버 목록에 아직 안 올라온 운행 때문에 꺼버리면 멀쩡한 기록을 지운다.
 *  · 실패는 조용히 넘어간다. 궤적 보기가 이것 때문에 느려지거나 막히면 안 된다.
 *  · 한 폰만 쓰는 기사에게도 이득이다 — 앱이 놓친 구간이 같이 메워진다.
 */
object TrackMerge {

    private val SERVER = com.callradar.app.Endpoint.base
    private const val PREFS = "callradar_prefs"

    /**
     * 그 영업일의 운행 구간으로 로컬 궤적을 다시 칠한다.
     * @param dayKst 'YYYY-MM-DD' (그 날짜의 운행만 받아온다)
     * @param onDone 바뀐 점 수 (0이면 바뀐 게 없다)
     */
    fun repaint(ctx: Context, dayKst: String, onDone: (Int, Int, Int) -> Unit = { _, _, _ -> }) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uid = p.getString("user_id", "") ?: ""
        if (uid.isBlank()) { onDone(0, 0, 0); return }
        Thread {
            var changed = 0
            var trips = 0      // 서버에서 받은 운행 수
            var skipped = 0    // 종료시각이 없거나 6시간을 넘어 쓰지 못한 운행 수
            try {
                val dayStart = p.getInt("day_start_hour", 0)
                val url = "$SERVER/api/trips/$uid?date=$dayKst&dayStart=$dayStart&limit=300"
                val conn = (URL(url).openConnection().apply {
                    Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 20000 }
                val raw = conn.inputStream.bufferedReader().readText()
                conn.disconnect()

                val arr = JSONArray(raw)
                trips = arr.length()
                val db = LocalTrackDatabase.getInstance(ctx)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val s = parseTs(o.optString("started_at", ""))
                    val e = parseTs(o.optString("ended_at", ""))
                    /* [2026-11-16] 종료시각이 없는 운행이 실제로 있다 — 우버 종료 감지를 놓친 건.
                     *  그런 건 칠할 구간 자체가 없으므로 **그 운행 거리만큼 공차로 남는다.**
                     *  조용히 버리지 않고 세어서 화면에 알린다. 궤적이 왜 덜 칠해졌는지의 답이다. */
                    if (s <= 0L || e <= s) { skipped++; continue }
                    /* 하루를 넘는 구간은 쓰지 않는다. 종료 감지를 놓쳐 몇 시간씩 열려 있던
                     *  유령 운행이 궤적을 통째로 실차로 칠해버리는 걸 막는다. */
                    if (e - s > 6L * 60 * 60 * 1000) { skipped++; continue }
                    changed += db.markLoadedBetween(s, e)
                }
            } catch (ex: Exception) {
                // 네트워크·형식 오류 — 조용히 넘어간다. 궤적은 원래대로 보인다.
            }
            onDone(changed, trips, skipped)
        }.start()
    }

    /** 서버가 주는 ISO 시각 → epoch ms. 못 읽으면 0. */
    private fun parseTs(s: String): Long {
        if (s.isBlank()) return 0L
        return try {
            // "2026-11-15T01:43:16.751Z" 형태
            val f = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("UTC")
            f.parse(s.substring(0, 19))?.time ?: 0L
        } catch (e: Exception) { 0L }
    }
}
