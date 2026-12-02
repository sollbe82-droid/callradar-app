package com.callradar.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 기사 거점(홈) — 귀로 판정의 기준점.
 *
 *  ── 왜 ─────────────────────────────────────────────────────────
 *  귀로는 기사마다 다른 값이다. 대표 정의:
 *   "수원기사는 서울이나 용인이나 인천에 갔을 때 다시 수원으로 오는 걸 귀로라고 하고,
 *    서울기사는 인천이나 파주나 수원이나 평택에 갔을 때 다시 돌아오는 걸 귀로라고 해."
 *  그런데 서버·앱 어디에도 기사 지역이라는 개념이 없었다(서버는 서울 좌표 박스 하나였다).
 *
 *  ── 왜 폰에 저장하나 ──────────────────────────────────────────
 *  거점은 문자열 하나다. 폰에 들고 있으면
 *   · 콜이 잡히는 순간 서버에 묻지 않고 **그 자리에서** 시내/나가는콜/귀로를 가린다
 *   · 네트워크가 끊겨도 판단이 된다
 *   · 운행을 올릴 때 시(절대값)와 상대구분을 같이 실어 보낼 수 있다
 *  앱은 이미 운행마다 역지오코딩으로 region("서울특별시 서초구 양재동")을 받는데
 *  마지막 토큰(동)만 쓰고 시 이름을 **매번 버리고 있었다.** 그걸 주워 쓰는 것이다.
 *
 *  ── 절대값과 상대구분을 둘 다 보내는 이유 ────────────────────
 *  상대구분은 그 기사 기준이다. 용인 기사가 용인 안에서 돈 콜은 그 기사에겐 '시내'지만
 *  서울 기사에겐 귀로다. 전체 기사 데이터를 묶어 보는 쪽은 절대값(시)이 있어야
 *  읽는 사람 거점으로 다시 가릴 수 있다. 상대구분은 그 기사의 즉시 판단용이다.
 */
object HomeBase {

    private val SERVER = com.callradar.app.Endpoint.base
    private const val PREFS = "callradar_prefs"
    const val KEY_CITY = "home_city"
    /** 서버에 물어봤고 "아직 없다"는 답을 받았다 = 팝업을 띄워도 되는 상태 */
    const val KEY_ASKED = "home_city_asked"
    /** 기록 기준 제안값. 저장된 거점이 아니다 — 팝업에서 미리 골라주는 용도만. */
    const val KEY_SUGGEST = "home_city_suggest"

    /** 제안값(기록 기준). 없으면 빈 문자열. */
    fun suggest(ctx: Context): String = p(ctx).getString(KEY_SUGGEST, "") ?: ""

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 내 거점 시. 없으면 빈 문자열. */
    fun city(ctx: Context): String = p(ctx).getString(KEY_CITY, "") ?: ""

    fun save(ctx: Context, city: String) {
        p(ctx).edit().putString(KEY_CITY, city).putBoolean(KEY_ASKED, true).apply()
    }

    /**
     * region 문자열에서 시를 뽑는다. 서버의 cr_city() 와 **같은 규칙**이어야 한다 —
     * 한쪽만 고치면 폰이 보낸 시와 서버가 채운 시가 달라져 집계가 조용히 갈라진다.
     *  · 1단계가 특별시·광역시·특별자치시면 그게 시   (서울특별시 → 서울)
     *  · 아니면 2단계의 첫 토큰이 시                  (경기도 용인시 처인구 → 용인)
     *  · 꼬리의 시/군은 뗀다
     */
    fun cityOfRegion(region: String?): String? {
        val s = (region ?: "").trim()
        if (s.isEmpty()) return null
        val parts = s.split(Regex("\\s+"))
        var a = parts.getOrNull(0)?.trim() ?: return null
        /* [2026-11-14 수정] 카카오는 1단계를 **약칭**으로 준다 — "서울특별시"가 아니라 "서울".
         *  접미사만 보고 가리면 서울이 안 걸려 2단계(강남구)로 떨어진다. 실측으로 그랬다. */
        for (suf in listOf("특별자치시", "특별자치도", "특별시", "광역시", "도")) {
            if (a.endsWith(suf) && a.length > suf.length) { a = a.removeSuffix(suf); break }
        }
        if (a in METRO) return a
        var b = parts.getOrNull(1)?.trim()
        if (b.isNullOrEmpty()) return null
        b = b.removeSuffix("시").removeSuffix("군")
        return if (b == "광주") "광주(경기)" else b   // 광역시와 겹치는 유일한 이름
    }

    private val METRO = setOf("서울", "부산", "대구", "인천", "광주", "대전", "울산", "세종")

    /** 이 시가 내 거점인가 → 운행에 실어 보낼 상대구분. 거점을 모르면 null(보내지 않는다). */
    fun relOf(ctx: Context, city: String?): String? {
        val home = city(ctx)
        if (home.isBlank() || city.isNullOrBlank()) return null
        return if (city == home) "home" else "out"
    }

    /**
     * 서버에서 거점을 당겨와 로컬 빈 칸을 메운다. 실패는 조용히 넘어간다.
     * onResult(city) — 서버에도 없으면 null. 그때만 강제 팝업을 띄운다.
     *
     * [중요] 네트워크 실패와 '거점 없음'을 구분한다. 실패를 '없음'으로 읽고 팝업을 띄우면
     *  권역이 안 잡힌 지하주차장·터널에서 앱이 통째로 막힌다. 모르면 띄우지 않는다.
     */
    fun fetch(ctx: Context, userId: String, onResult: (String?) -> Unit) {
        val cached = city(ctx)
        if (cached.isNotBlank()) { onResult(cached); return }
        if (userId.isBlank()) return
        Thread {
            try {
                val conn = (URL("$SERVER/api/home/$userId").openConnection().apply {
                    Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }
                val j = JSONObject(conn.inputStream.bufferedReader().readText())
                conn.disconnect()
                val home = j.optJSONObject("home")
                val c = home?.optString("city", "") ?: ""
                if (c.isNotBlank()) { save(ctx, c); onResult(c) }
                else {
                    // 제안값(기록 기준)을 캐시해 둔다 — 팝업에서 미리 골라줘 탭을 한 번 줄인다.
                    val sug = j.optJSONObject("suggest")?.optString("city", "") ?: ""
                    p(ctx).edit().putBoolean(KEY_ASKED, true).putString(KEY_SUGGEST, sug).apply()
                    onResult(null)
                }
            } catch (e: Exception) {
                // 네트워크 실패 — 아무 결론도 내지 않는다. 다음 실행에서 다시 묻는다.
            }
        }.start()
    }

    /** 도별 거점 목록. 서버가 geo_cache 에 실제로 있는 시만 준다(코드에 박은 목록이 아니다). */
    fun cities(onResult: (List<Pair<String, List<String>>>) -> Unit) = citiesEx { list, _ -> onResult(list) }

    /* ★★ [2026-12-02] **기사 1189 — "내 거점 누르는데 아무것도 반응 안 해서 못 넘어간다."**
     *
     *  원인은 두 겹이었다.
     *   ① 서버 /api/home/cities 가 24초 걸렸다(매번 통계를 다시 셌다). 아래 readTimeout 이
     *      20초라 **항상** 타임아웃이었다. → 서버는 캐시를 넣어 157ms 로 고쳤다.
     *   ② 그런데 앱은 실패를 **빈 목록**으로 돌려줬다. 팝업은 "목록을 불러오는 중…" 을
     *      영원히 띄우고, 이 팝업은 닫을 수도 없다(거점을 골라야 끝나게 만들었다).
     *      즉 **한 번 실패하면 앱이 거기서 잠긴다.** 1189 가 본 화면이 그것이다.
     *
     *  서버만 고치면 이번 건은 지나가지만, 다음에 서버가 한 번 느려지면 똑같이 잠긴다.
     *  그래서 앱 쪽도 막는다 — 재시도 1회, 넉넉한 타임아웃, 한 번 받은 목록은 들고 있기,
     *  그리고 **실패를 실패라고 알려주기**(빈 목록과 구분). 팝업은 그걸 받아 버튼을 띄운다. */
    @Volatile private var cached: List<Pair<String, List<String>>> = emptyList()

    fun citiesEx(onResult: (List<Pair<String, List<String>>>, Boolean) -> Unit) {
        cached.takeIf { it.isNotEmpty() }?.let { onResult(it, true); return }
        Thread {
            var last: Exception? = null
            for (attempt in 0..1) {                       // 한 번 더 해본다 — 콜드스타트 한 번에 걸리는 일이 잦다
                try {
                    val conn = (URL("$SERVER/api/home/cities").openConnection() as HttpURLConnection)
                        .apply { connectTimeout = 10000; readTimeout = 30000 }
                    val j = JSONObject(conn.inputStream.bufferedReader().readText())
                    conn.disconnect()
                    val prov = j.optJSONObject("provinces") ?: JSONObject()
                    val out = mutableListOf<Pair<String, List<String>>>()
                    for (k in prov.keys()) {
                        val arr = prov.optJSONArray(k) ?: continue
                        val list = mutableListOf<String>()
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.optString("city", "")?.let { if (it.isNotBlank()) list.add(it) }
                        }
                        if (list.isNotEmpty()) out.add(k to list)
                    }
                    val sorted = out.sortedBy { it.first }
                    if (sorted.isNotEmpty()) cached = sorted
                    onResult(sorted, true)
                    return@Thread
                } catch (e: Exception) { last = e; Thread.sleep(1200) }
            }
            android.util.Log.e("HomeBase", "cities 실패: ${last?.message}")
            onResult(emptyList(), false)                  // false = 못 받았다. 빈 목록과 다르다.
        }.start()
    }

    /** 거점 저장(서버 + 로컬). city 또는 lat/lng 중 하나. */
    fun set(ctx: Context, userId: String, city: String?, lat: Double?, lng: Double?, onDone: (String?) -> Unit) {
        Thread {
            try {
                val body = JSONObject().apply {
                    if (!city.isNullOrBlank()) put("city", city)
                    if (lat != null && lng != null) { put("lat", lat); put("lng", lng) }
                }
                val conn = (URL("$SERVER/api/home/$userId").openConnection().apply {
                    Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 8000; readTimeout = 15000
                }
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                val txt = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val c = JSONObject(txt).optJSONObject("home")?.optString("city", "") ?: ""
                if (c.isNotBlank()) { save(ctx, c); onDone(c) } else onDone(null)
            } catch (e: Exception) { onDone(null) }
        }.start()
    }
}
