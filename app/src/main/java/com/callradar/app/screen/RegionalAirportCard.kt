package com.callradar.app.screen

/* ════════════════════════════════════════════════════════════════
 * [2026-12-13] 지역 공항 카드 — 김포·김해·제주·대구·청주 등 (한국공항공사 14곳)
 *
 *  대표: "김포공항 정보는 왜 없지" → "각 지역 기사 지역 공항도 맞게".
 *  기본은 내 위치에서 **가장 가까운 공항**을 서버가 고른다. 기사가 직접 고르면 그걸 기억한다.
 *
 *  인천과 달리 택시 대기 대수·승객 수는 공개 데이터가 없다 → **편수로만** 말한다.
 *  못 받았을 때 '0편'을 보여주지 않는다(정관: 0 은 '빈 공항'으로 읽힌다).
 * ════════════════════════════════════════════════════════════════ */

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class RegHour(val h: Int, val total: Int, val dom: Int, val intl: Int, val delayed: Int)
data class RegFlight(val time: String, val sch: String, val flight: String, val airline: String, val from: String,
                     val intl: Boolean, val status: String, val delayMin: Int, val cancelled: Boolean, val arrived: Boolean)
data class RegAirport(val ok: Boolean, val code: String, val name: String, val km: Int?, val asOf: String,
                      val next60: Int, val next60Intl: Int, val next60Delayed: Int, val cancelled: Int,
                      val hours: List<RegHour>, val flights: List<RegFlight>, val stale: Boolean, val loading: Boolean,
                      val airports: List<Pair<String, String>>)

private fun parseRegional(j: JSONObject): RegAirport {
    val n = j.optJSONObject("next60")
    val hs = j.optJSONArray("hours"); val fs = j.optJSONArray("flights"); val ap = j.optJSONArray("airports")
    return RegAirport(
        ok = j.optBoolean("ok", false), code = j.optString("code"), name = j.optString("name"),
        km = if (j.isNull("km") || !j.has("km")) null else j.optInt("km"), asOf = j.optString("asOf"),
        next60 = n?.optInt("total") ?: 0, next60Intl = n?.optInt("intl") ?: 0, next60Delayed = n?.optInt("delayed") ?: 0,
        cancelled = j.optInt("cancelledToday"),
        hours = (0 until (hs?.length() ?: 0)).map { i -> hs!!.getJSONObject(i).let { RegHour(it.optInt("h"), it.optInt("total"), it.optInt("dom"), it.optInt("intl"), it.optInt("delayed")) } },
        flights = (0 until (fs?.length() ?: 0)).map { i -> fs!!.getJSONObject(i).let {
            RegFlight(it.optString("time"), it.optString("sch"), it.optString("flight"), it.optString("airline"), it.optString("from"),
                it.optString("line") == "I", it.optString("status"), it.optInt("delayMin"), it.optBoolean("cancelled"), it.optBoolean("arrived")) } },
        stale = j.optBoolean("stale", false), loading = j.optBoolean("loading", false),
        airports = (0 until (ap?.length() ?: 0)).map { i -> ap!!.getJSONObject(i).let { it.optString("code") to it.optString("name") } },
    )
}

/** 가까운 지역 공항 코드(기사가 고른 게 없을 때 서버가 위치로 고른 값) — 인천 카드보다 위에 둘지 정하는 데 쓴다. */
@Composable
fun RegionalAirportCard(card: Color, accent: Color, muted: Color, onLoaded: (String, String) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
    var picked by remember { mutableStateOf(prefs.getString("regional_airport_code", "") ?: "") }
    var data by remember { mutableStateOf<RegAirport?>(null) }
    var failed by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }

    LaunchedEffect(picked) {
        data = null; failed = false
        while (true) {
            val r = withContext(Dispatchers.IO) {
                try {
                    val q = if (picked.isNotBlank()) "code=$picked" else {
                        val la = com.callradar.app.LocationTrackingService.currentLat
                        val lo = com.callradar.app.LocationTrackingService.currentLng
                        if (la != 0.0) "lat=$la&lng=$lo" else "code=GMP"
                    }
                    val conn = (URL("${Config.SERVER_URL}/api/airport/regional?$q").openConnection().apply {
                        com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                    } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000 }
                    val txt = conn.inputStream.bufferedReader().readText(); conn.disconnect()
                    parseRegional(JSONObject(txt))
                } catch (e: Exception) { null }
            }
            if (r != null && r.ok) { data = r; failed = false; onLoaded(r.code, r.name) }
            else if (data == null && r?.loading != true) failed = true
            // 서버가 아직 받는 중이면 금방 다시, 받았으면 2분 뒤(서버 캐시가 10분이라 더 자주 물어도 같은 값)
            delay(if (r?.loading == true && data == null) 15_000L else 120_000L)
        }
    }

    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(20.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("✈️ ${data?.name ?: "지역 공항"} 도착편", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                    val sub = buildString {
                        if (picked.isBlank()) append("내 위치에서 가장 가까운 공항") else append("직접 고른 공항")
                        data?.km?.let { append(" · ${it}km") }
                        data?.asOf?.takeIf { it.isNotBlank() }?.let { append(" · $it 기준") }
                        if (data?.stale == true) append(" · 이전 값")
                    }
                    Text(sub, fontSize = 11.sp, color = muted)
                }
                Text("공항 바꾸기", fontSize = 12.sp, color = accent, modifier = Modifier.clickable { showPicker = !showPicker }.padding(6.dp))
            }

            if (showPicker) {
                Spacer(Modifier.height(8.dp))
                val list = data?.airports?.takeIf { it.isNotEmpty() } ?: listOf("GMP" to "김포공항", "PUS" to "김해공항", "CJU" to "제주공항", "TAE" to "대구공항", "CJJ" to "청주공항", "KWJ" to "광주공항")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val chips = listOf("" to "가까운 곳") + list
                    chips.forEach { (c, nm) ->
                        val sel = c == picked
                        Text(nm.removeSuffix("공항"), fontSize = 13.sp,
                            color = if (sel) Color.Black else AppTheme.text,
                            modifier = Modifier.background(if (sel) accent else Color(0xFF1B2233), RoundedCornerShape(10.dp))
                                .clickable { picked = c; prefs.edit().putString("regional_airport_code", c).apply(); showPicker = false }
                                .padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                }
            }

            Spacer(Modifier.height(14.dp)); HorizontalDivider(color = AppTheme.surface2); Spacer(Modifier.height(14.dp))

            val d = data
            when {
                d == null && failed -> Text("도착편 정보를 못 가져왔어요. 잠시 후 다시 불러옵니다.", fontSize = 13.sp, color = Color(0xFFF59E0B))
                d == null -> Text("불러오는 중...", fontSize = 13.sp, color = muted)
                else -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f).background(Color(0xFF1B2233), RoundedCornerShape(12.dp)).padding(14.dp)) {
                            Text("다음 1시간 도착", fontSize = 12.sp, color = muted)
                            Text("${d.next60}편", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color(0xFF10B981))
                            if (d.next60Intl > 0) Text("국제선 ${d.next60Intl}편 포함", fontSize = 11.sp, color = muted)
                        }
                        Column(Modifier.weight(1f).background(Color(0xFF1B2233), RoundedCornerShape(12.dp)).padding(14.dp)) {
                            Text("지연 · 결항", fontSize = 12.sp, color = muted)
                            Text("${d.next60Delayed} · ${d.cancelled}", fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                color = if (d.next60Delayed + d.cancelled > 0) Color(0xFFF59E0B) else AppTheme.text)
                            Text("지연은 15분 이상 · 결항은 오늘 전체", fontSize = 11.sp, color = muted)
                        }
                    }
                    // 시간대별 도착 몰림 — 가장 많은 시간대를 강조
                    if (d.hours.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text("시간대별 도착편", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                        Spacer(Modifier.height(8.dp))
                        val mx = (d.hours.maxOfOrNull { it.total } ?: 0).coerceAtLeast(1)
                        d.hours.forEach { h ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(String.format("%02d시", h.h), fontSize = 12.sp, color = muted, modifier = Modifier.width(36.dp))
                                Box(Modifier.weight(1f).height(14.dp)) {
                                    Box(Modifier.fillMaxHeight().fillMaxWidth(h.total.toFloat() / mx)
                                        .background(if (h.total == mx && h.total > 0) accent else Color(0xFF3B4A66), RoundedCornerShape(4.dp)))
                                }
                                Text("${h.total}편" + (if (h.intl > 0) " (국제 ${h.intl})" else ""), fontSize = 12.sp, color = AppTheme.text,
                                    modifier = Modifier.padding(start = 8.dp).width(86.dp))
                            }
                        }
                    }
                    // 곧 도착할 편
                    if (d.flights.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text("곧 도착", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                        Spacer(Modifier.height(6.dp))
                        val shown = if (showAll) d.flights else d.flights.filter { !it.arrived }.take(6)
                        shown.forEach { f ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(f.time, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                    color = if (f.cancelled) muted else AppTheme.text, modifier = Modifier.width(52.dp))
                                Column(Modifier.weight(1f)) {
                                    Text("${f.from} · ${f.flight}" + (if (f.intl) " · 국제" else ""), fontSize = 13.sp, color = AppTheme.text)
                                    Text(f.airline, fontSize = 11.sp, color = muted)
                                }
                                val (st, col) = when {
                                    f.cancelled -> "결항" to Color(0xFFEF4444)
                                    f.delayMin >= 15 -> "${f.delayMin}분 지연" to Color(0xFFF59E0B)
                                    f.status.isNotBlank() -> f.status to Color(0xFF10B981)
                                    else -> "예정" to muted
                                }
                                Text(st, fontSize = 12.sp, color = col)
                            }
                        }
                        Text(if (showAll) "접기" else "전체 보기", fontSize = 12.sp, color = accent,
                            modifier = Modifier.clickable { showAll = !showAll }.padding(top = 6.dp))
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("택시 대기 대수·승객 수는 한국공항공사가 공개하지 않아 편수로만 보여드려요", fontSize = 11.sp, color = muted)
                }
            }
        }
    }
}
