package com.callradar.app.screen

import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 귀로 카드 — 홈의 매출 바로 아래. **거점 밖에 있을 때만** 펼쳐진다.
 *
 * ★ 왜 만들었나 (2026-11-30 대표 지시: "귀로도 새로 리뉴얼해서 잘 보이는 곳에 배치")
 *   귀로는 지금까지 **결제 직후 5초 오버레이 하나**가 유일한 출구였다.
 *   운전 중에 뜨고 5초 뒤 사라진다. 놓치면 다시 볼 방법이 없다.
 *   그런데 기사가 "그럼 어디로 가지"를 제일 오래 고민하는 건 손님 내려주고
 *   **차 세워놓고 있는 동안**이고, 그때 보는 화면이 홈이다. 그 자리에 없었다.
 *
 *   검증(2026-11-30): 서버는 제대로 답하고 있었다 —
 *     인천공항 서울행 50%(표본 154) · 1순위 운서동(1터) 75%
 *     고양 5.6%(18) · 1순위 고촌읍 44%
 *     용인은 표본 4건이라 침묵(설계대로 — 추측 숫자를 주지 않는다)
 *   즉 기능이 아니라 **출구**가 문제였다.
 *
 * ★ 조회를 아끼는 이유
 *   dest(동네 이름)가 있어야 서버가 답한다 → 역지오코딩 1회 + 귀로 1회 = 2회다.
 *   홈을 열 때마다 두 번씩 때리면 안 된다. 같은 자리(700m)·10분 안이면 캐시를 쓴다.
 *
 * ★ 거점 안에서는 접힌 한 줄로 조용히 있는다.
 *   서울에서 서울 콜은 그냥 콜이다. 그 자리에 숫자를 띄우면 아무 뜻 없는 숫자가
 *   매일 보이고, 기사는 이 카드를 무시하는 법을 배운다.
 */

private const val PREFS = "callradar_prefs"
private const val K_AT = "hw_card_at"
private const val K_LAT = "hw_card_lat"
private const val K_LNG = "hw_card_lng"
private const val K_JSON = "hw_card_json"
private const val FRESH_MS = 10 * 60_000L
private const val SAME_SPOT_M = 700.0

private class Hw(
    val place: String, val homeCity: String, val isOut: Boolean,
    val ratio: Double, val sample: Int, val count: Int, val thin: Boolean,
    val scope: String, val top: List<Top>
)
/** 순위 한 줄. sample 을 같이 들고 다닌다 — 표본을 숨기면 3건짜리 100% 가 진짜처럼 보인다. */
private class Top(val name: String, val ratio: Double, val km: Double, val count: Int, val sample: Int)

private fun parse(txt: String): Hw? = try {
    val j = JSONObject(txt)
    val h = j.optJSONObject("homeward")
    val tops = mutableListOf<Top>()
    h?.optJSONArray("top")?.let { arr ->
        for (i in 0 until minOf(arr.length(), 3)) {
            val o = arr.optJSONObject(i) ?: continue
            tops.add(Top(o.optString("name", ""), o.optDouble("ratio", 0.0),
                o.optDouble("km", -1.0), o.optInt("count", 0), o.optInt("sample", 0)))
        }
    }
    Hw(
        place = j.optString("dest", ""),
        homeCity = h?.optString("homeCity", "") ?: "",
        isOut = j.optBoolean("isOut", false),
        ratio = if (h == null || h.isNull("ratio")) -1.0 else h.optDouble("ratio", -1.0),
        sample = h?.optInt("sample", 0) ?: 0,
        count = h?.optInt("count", 0) ?: 0,
        thin = h?.optBoolean("thin", false) ?: false,
        scope = h?.optString("scope", "3km") ?: "3km",
        top = tops
    )
} catch (e: Exception) { null }

@SuppressLint("MissingPermission")
private fun lastLoc(ctx: Context): Pair<Double, Double>? = try {
    val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    var best: android.location.Location? = null
    for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
        val l = try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } ?: continue
        if (best == null || l.time > best!!.time) best = l
    }
    best?.let { it.latitude to it.longitude }
} catch (e: Exception) { null }

private fun meters(a: Double, b: Double, c: Double, d: Double): Double {
    val r = 6371000.0
    val t = { x: Double -> x * Math.PI / 180 }
    val dl = t(c - a); val dg = t(d - b)
    val h = Math.sin(dl / 2) * Math.sin(dl / 2) +
            Math.cos(t(a)) * Math.cos(t(c)) * Math.sin(dg / 2) * Math.sin(dg / 2)
    return 2 * r * Math.asin(minOf(1.0, Math.sqrt(h)))
}

private fun fetchHw(ctx: Context, userId: String, lat: Double, lng: Double): String? {
    fun get(u: String): String {
        val c = (URL(u).openConnection().apply {
            com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
        } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }
        val s = c.inputStream.bufferedReader().readText(); c.disconnect(); return s
    }
    val base = com.callradar.app.Endpoint.base
    /* ① 좌표 → 동네 이름. 서버는 dest(이름) 없이는 답하지 않는다. */
    val dong = try {
        val g = JSONObject(get("$base/api/geocode/reverse?x=$lng&y=$lat&user_id=$userId"))
        (g.optString("dong", "").ifBlank { g.optString("name", "") }).trim()
    } catch (e: Exception) { "" }
    if (dong.isBlank()) return null
    /* ② 귀로 전망 */
    return try {
        get("$base/api/return-outlook/$userId?dest=" +
                java.net.URLEncoder.encode(dong.split(" ")[0], "UTF-8") +
                "&lat=$lat&lng=$lng&src=home")
    } catch (e: Exception) { null }
}

@Composable
fun HomewardCard(userId: String, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var hw by remember { mutableStateOf<Hw?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(userId, tick) {
        if (userId.isBlank()) return@LaunchedEffect
        val loc = lastLoc(ctx) ?: return@LaunchedEffect
        /* 캐시: 같은 자리에서 10분 안이면 다시 묻지 않는다. 수동 새로고침(tick)은 무조건 다시 묻는다. */
        val at = prefs.getLong(K_AT, 0L)
        val cLat = prefs.getFloat(K_LAT, 0f).toDouble()
        val cLng = prefs.getFloat(K_LNG, 0f).toDouble()
        val cached = prefs.getString(K_JSON, null)
        val fresh = cached != null && System.currentTimeMillis() - at < FRESH_MS &&
                cLat != 0.0 && meters(cLat, cLng, loc.first, loc.second) < SAME_SPOT_M
        if (fresh && tick == 0) { hw = parse(cached!!); return@LaunchedEffect }

        loading = true
        val txt = withContext(Dispatchers.IO) { fetchHw(ctx, userId, loc.first, loc.second) }
        loading = false
        if (txt != null) {
            hw = parse(txt)
            prefs.edit().putString(K_JSON, txt).putLong(K_AT, System.currentTimeMillis())
                .putFloat(K_LAT, loc.first.toFloat()).putFloat(K_LNG, loc.second.toFloat()).apply()
        }
    }

    val h = hw ?: return
    val home = h.homeCity.ifBlank { "거점" }

    /* ── 거점 안: 접힌 한 줄. 눌러도 되지만 평소엔 눈에 안 걸린다. ── */
    if (!h.isOut) {
        Row(modifier.fillMaxWidth().clickable { tick++ }.padding(vertical = 6.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("🧭 ${home} 안 — 귀로는 시외에서 켜집니다", fontSize = 12.sp, color = Color(0xFF9CA3AF))
        }
        return
    }

    /* ── 거점 밖: 펼친다. ── */
    val hasRatio = h.ratio >= 0
    if (!hasRatio && h.top.isEmpty() && h.sample == 0) {
        /* 기록이 **한 건도** 없을 때만 이 분기다. 빈 카드를 띄우면 고장으로 읽히니 이유를 쓴다. */
        Row(modifier.fillMaxWidth()
            .background(Color(0xFF1F2937), RoundedCornerShape(12.dp))
            .clickable { tick++ }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("🧭 ${h.place} — ${home} 밖", fontSize = 14.sp,
                    fontWeight = FontWeight.Bold, color = Color(0xFFE5E7EB))
                Spacer(Modifier.height(3.dp))
                Text("이 동네에서 내린 기록이 아직 없습니다", fontSize = 11.sp,
                    color = Color(0xFF9CA3AF), lineHeight = 16.sp)
            }
        }
        return
    }

    Column(modifier.fillMaxWidth()
        .background(Color(0xFF14532D), RoundedCornerShape(14.dp))
        .clickable { tick++ }.padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("🧭 ${h.place} — ${home} 밖", fontSize = 14.sp,
                fontWeight = FontWeight.Bold, color = Color(0xFFD1FAE5))
            Spacer(Modifier.weight(1f))
            /* ★ [2026-11-30] 표본이 얇으면 비율 대신 **건수**를 쓴다.
             *  대표 지적: 표본 적은 곳을 빼버리면 제일 막막한 동네에서 아무 말도 못 한다.
             *  "4건 중 1건"은 추측이 아니라 사실이고, 적다는 사실 자체가 정보다 —
             *  "여기는 서울행 콜이 거의 없다"는 뜻이다. '5.8%' 같은 비율 모양만 안 만든다. */
            if (hasRatio) Text("${home}행 ${h.ratio}%", fontSize = 15.sp,
                fontWeight = FontWeight.Bold, color = Color(0xFF6EE7B7))
            else if (h.sample > 0) Text("${h.sample}건 중 ${h.count}건", fontSize = 15.sp,
                fontWeight = FontWeight.Bold, color = Color(0xFFFCD34D))
        }
        Spacer(Modifier.height(2.dp))
        /* ★ [2026-11-30] 어느 범위로 센 숫자인지 밝힌다.
         *  평택처럼 넓은 시는 3km 로 3건이 안 되면 서버가 시 전체로 넓혀서 센다.
         *  넓힌 걸 숨기면 "여기 2건"이 내 자리 2건인 줄 알게 된다 — 기준을 같이 쓴다. */
        val base = if (h.scope == "3km") "여기(3km)" else h.scope
        if (hasRatio) {
            Text("$base ${h.sample}건 기준", fontSize = 11.sp, color = Color(0xFF86EFAC))
        } else if (h.sample > 0) {
            Text("$base ${h.sample}건 — 표본이 적어 비율로는 말하기 어렵습니다",
                fontSize = 11.sp, color = Color(0xFFFDE68A), lineHeight = 16.sp)
        }
        if (h.top.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            /* ★ [2026-11-30] 1건짜리도 보여주기로 했으니(대표: "한 건이라도 있었으면
             *  알려주는 게 좋지 않을까? 그래야 계속 늘어나는 거야") 문구가 과장되면 안 된다.
             *  전부 표본이 얇으면 "잘 잡히는 곳"이 아니라 **"기록이 있는 곳"**이다.
             *  같은 화면에서 1건을 1순위라고 부르는 순간 기사는 그 숫자를 믿고 움직인다. */
            val thinTop = h.top.all { it.sample < 8 }
            Text(if (thinTop) "${home}행 기록이 있는 곳" else "${home}행이 잘 잡히는 곳",
                fontSize = 11.sp, color = Color(0xFF86EFAC))
            if (thinTop) {
                Spacer(Modifier.height(2.dp))
                Text("아직 기록이 적습니다 — 다닐수록 정확해집니다",
                    fontSize = 10.sp, color = Color(0xFF86EFAC))
            }
            Spacer(Modifier.height(5.dp))
            h.top.forEachIndexed { i, t ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        color = Color(0xFF065F46),
                        modifier = Modifier.background(Color(0xFF6EE7B7), RoundedCornerShape(50))
                            .padding(horizontal = 6.dp, vertical = 1.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(t.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Color(0xFFECFDF5))
                    Spacer(Modifier.weight(1f))
                    /* 거리를 꼭 같이 쓴다. "9km 밖 1순위"와 "2km 옆 1순위"는 전혀 다른 말이다.
                     * ★ [2026-11-30 대표 실측] 시외에서 콜이 뜨는 범위는 5km 이고,
                     *   10km 는 "도시가 조금 먼 데"의 희박한 경우다. 그래서 5km 를 넘으면
                     *   거리를 다른 색으로 표시한다 — 같은 1순위가 아니라는 걸 눈으로 알게. */
                    if (t.km >= 0) Text("${t.km}km", fontSize = 11.sp,
                        color = if (t.km <= 5) Color(0xFF86EFAC) else Color(0xFFFCD34D))
                    Spacer(Modifier.width(10.dp))
                    /* ★ 표본이 얇은 순위는 비율 대신 건수로 쓴다. 3건 중 3건을 '100%'로 띄우면
                     *  기사가 그 숫자를 믿고 20km 를 간다. 같은 사실을 거짓말 안 되는 모양으로 쓴다. */
                    if (t.sample >= 8) Text("${t.ratio}%", fontSize = 13.sp,
                        fontWeight = FontWeight.Bold, color = Color(0xFF6EE7B7))
                    else Text("${t.sample}건중${t.count}", fontSize = 12.sp,
                        fontWeight = FontWeight.Bold, color = Color(0xFFFCD34D))
                }
            }
        }
        if (loading) {
            Spacer(Modifier.height(6.dp))
            Text("확인 중…", fontSize = 11.sp, color = Color(0xFF86EFAC))
        }
    }
}
