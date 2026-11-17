// ===== RadarScreen v2 (2026-07) — AI + 지도 통합 '레이더' 탭 =====
// 근무세션(work_start)이 지도의 '모드'를 조종한다:
//  · 근무중(work_start>0) → 라이브 코파일럿
//  · 대기/퇴근후(work_start==0) → 작전/회고 지도
// v2: 맛집(유저 좋은자리) 원터치 등록 + 목록 · 지금 시간대 '돈되는곳/피할곳' 데이터 스트립.
package com.callradar.app.screen

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private data class Hotspot(val id: Int, val name: String, val timeBand: String, val note: String, val hasLoc: Boolean, val confirmed: Int)
private data class RSpot(val name: String, val cnt: Int, val avg: Int, val dist: Double)   // [v26] 개인레이더 스팟(거리 포함)

@Composable
fun RadarScreen(userId: String, embedded: Boolean = false) {
    val ctx = LocalContext.current
    val prefs = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
    val scope = rememberCoroutineScope()
    val server = Config.SERVER_URL
    val workStart = remember { prefs.getLong("work_start", 0L) }
    val live = workStart > 0L
    LaunchedEffect(Unit) { com.callradar.app.Telemetry.log(ctx, "open_screen", "radar", meta = if (live) "live" else "plan") }

    val accent = Color(0xFFF5A623); val green = Color(0xFF10B981); val red = Color(0xFFEF4444); val muted = Color(0xFF9CA3AF)

    // ── 맛집(유저 좋은자리) ──
    var hotspots by remember { mutableStateOf<List<Hotspot>>(emptyList()) }
    var hsLoading by remember { mutableStateOf(true) }
    var hsError by remember { mutableStateOf(false) }
    var crowd by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }   // [v2] 크라우드: 이름, 등록 기사 수
    var showAdd by remember { mutableStateOf(false) }
    var addName by remember { mutableStateOf("") }
    var addTime by remember { mutableStateOf("") }
    var addNote by remember { mutableStateOf("") }
    var addLat by remember { mutableStateOf<Double?>(null) }
    var addLng by remember { mutableStateOf<Double?>(null) }
    var addBusy by remember { mutableStateOf(false) }
    var locMsg by remember { mutableStateOf("") }

    // [v24 진화①] 개인 레이더 — 본인 운행 기록 기반(하드코딩 아님). 데이터 충분(10건+)일 때만 노출.
    var pOrigins by remember { mutableStateOf<List<RSpot>>(emptyList()) }
    var pHours by remember { mutableStateOf<List<Pair<Int, Int>>>(emptyList()) }
    var pDests by remember { mutableStateOf<List<Triple<String, Int, Int>>>(emptyList()) }
    var pPersonalized by remember { mutableStateOf(false) }
    var pNearby by remember { mutableStateOf(false) }        // [v26] 위치기반 결과 여부
    var pDestPooled by remember { mutableStateOf(false) }    // [v54 ⑤⑥] 돈되는 목적지가 전체기사 통합 폴백인지
    var curLat by remember { mutableStateOf(0.0) }
    var curLng by remember { mutableStateOf(0.0) }

    // [v24] 레이더 AI 음성비서 — 개인 레이더 요약을 음성으로 안내(TTS)
    var ttsReady by remember { mutableStateOf(false) }
    val radarTts = remember { android.speech.tts.TextToSpeech(ctx) { s -> ttsReady = (s == android.speech.tts.TextToSpeech.SUCCESS) } }
    LaunchedEffect(ttsReady) { if (ttsReady) try { radarTts.language = java.util.Locale.KOREAN; radarTts.setSpeechRate(0.82f); radarTts.setPitch(1.0f) } catch (e: Exception) {} }   // [피드백] 음성 너무 빨라 못 알아듣던 것 → 0.82배로 천천히
    DisposableEffect(Unit) { onDispose { try { radarTts.stop(); radarTts.shutdown() } catch (e: Exception) {} } }
    val speakGuide: () -> Unit = {
        val sb = StringBuilder()
        if (pOrigins.isNotEmpty()) sb.append("지금 내 근처 ${pOrigins.first().name}에서 콜이 잘 잡혔어요. ")
        if (pHours.isNotEmpty()) sb.append("제일 잘 버는 시간은 ${pHours.first().first}시예요. ")
        if (pDests.isNotEmpty()) sb.append(if (pDestPooled) "이 근처 전체 기사 기준, 돈 되는 목적지는 ${pDests.first().first}입니다." else "지금 위치에서 돈 되는 목적지는 ${pDests.first().first}입니다.")
        val msg = if (sb.isEmpty()) "아직 데이터가 부족해요. 운행이 쌓이면 맞춤 안내를 해드릴게요." else sb.toString()
        try { radarTts.speak(msg, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "radar") } catch (e: Exception) {}
    }

    fun loadHotspots() {
        hsLoading = true; hsError = false
        scope.launch {
            try {
                // 콜드스타트(Render 무료 티어) 대비 넉넉한 타임아웃
                val resp = withContext(Dispatchers.IO) { (URL("$server/api/hotspots/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 30000 }.inputStream.bufferedReader().readText() }
                val arr = JSONArray(resp)
                hotspots = (0 until arr.length()).map { i -> val o = arr.getJSONObject(i); Hotspot(o.optInt("id"), o.optString("name"), o.optString("time_band"), o.optString("note"), !o.isNull("lat"), o.optInt("confirmed")) }
                hsError = false
            } catch (e: Exception) { hsError = true }
            hsLoading = false
        }
    }
    LaunchedEffect(Unit) { loadHotspots() }
    // [v26] 현재 위치 취득 (개인 레이더 = 내 근처 기준)
    LaunchedEffect(Unit) {
        try {
            val ok = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                     ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (ok) LocationServices.getFusedLocationProviderClient(ctx).lastLocation.addOnSuccessListener { loc -> if (loc != null) { curLat = loc.latitude; curLng = loc.longitude } }
        } catch (e: Exception) {}
    }
    // [v24 진화①/v26] 개인 레이더 로드 — 위치 오면 '내 근처(거리순)'로 재조회
    LaunchedEffect(curLat, curLng) {
        try {
            val hr = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Seoul")).get(java.util.Calendar.HOUR_OF_DAY)
            val loc = if (curLat != 0.0 && curLng != 0.0) "&lat=$curLat&lng=$curLng" else ""
            val resp = withContext(Dispatchers.IO) { (URL("$server/api/radar/personal/$userId?hour=$hr$loc").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 30000 }.inputStream.bufferedReader().readText() }
            val o = JSONObject(resp)
            pPersonalized = o.optBoolean("personalized", false)
            pNearby = o.optBoolean("nearby", false)
            pDestPooled = o.optBoolean("destPooled", false)
            val oa = o.optJSONArray("topOrigins")
            pOrigins = (0 until (oa?.length() ?: 0)).map { val x = oa!!.getJSONObject(it); RSpot(x.optString("name"), x.optInt("cnt"), x.optInt("avg_fare"), x.optDouble("dist_km", -1.0)) }.filter { it.name.isNotBlank() && !it.name.startsWith("TEST") }
            val da = o.optJSONArray("topDestinations")
            pDests = (0 until (da?.length() ?: 0)).map { val x = da!!.getJSONObject(it); Triple(x.optString("name"), x.optInt("cnt"), x.optInt("avg_fare")) }.filter { it.first.isNotBlank() && !it.first.startsWith("TEST") }
            val h = o.optJSONArray("bestHours"); pHours = (0 until (h?.length() ?: 0)).map { val x = h!!.getJSONObject(it); Pair(x.optInt("hour"), x.optInt("avg_fare")) }
        } catch (e: Exception) {}
    }
    // [v2] 크라우드 맛집 — 여러 기사가 등록한 자리
    LaunchedEffect(Unit) {
        val list = withContext(Dispatchers.IO) {
            try {
                val resp = (URL("$server/api/hotspots/crowd/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 30000 }.inputStream.bufferedReader().readText()
                val arr = JSONObject(resp).optJSONArray("spots")
                (0 until (arr?.length() ?: 0)).map { val o = arr!!.getJSONObject(it); Pair(o.optString("name").ifBlank { "이름 없음" }, o.optInt("drivers")) }
            } catch (e: Exception) { emptyList() }
        }
        crowd = list
    }

    @SuppressLint("MissingPermission")
    fun captureLoc() {
        addLat = null; addLng = null; locMsg = "위치 확인 중…"
        val granted = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!granted) { locMsg = "위치 권한이 없어 이름만 저장돼요"; return }
        try {
            LocationServices.getFusedLocationProviderClient(ctx).lastLocation
                .addOnSuccessListener { loc -> if (loc != null) { addLat = loc.latitude; addLng = loc.longitude; locMsg = "📍 현재 위치 담김" } else locMsg = "위치를 못 잡아 이름만 저장돼요" }
                .addOnFailureListener { locMsg = "위치를 못 잡아 이름만 저장돼요" }
        } catch (e: Exception) { locMsg = "위치를 못 잡아 이름만 저장돼요" }
    }

    fun saveHotspot() {
        if (addBusy || addName.isBlank()) return
        addBusy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val json = JSONObject().apply {
                        put("user_id", userId.toIntOrNull() ?: userId); put("name", addName.trim())
                        if (addLat != null) put("lat", addLat); if (addLng != null) put("lng", addLng)
                        put("time_band", addTime); put("note", addNote)
                    }
                    val conn = (URL("$server/api/hotspots").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                    conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }; conn.responseCode
                }
                addName = ""; addTime = ""; addNote = ""; addLat = null; addLng = null; locMsg = ""; showAdd = false
                loadHotspots()
            } catch (e: Exception) {}
            addBusy = false
        }
    }
    fun delHotspot(id: Int) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val conn = (URL("$server/api/hotspots/$id").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "DELETE"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                    conn.outputStream.use { it.write(JSONObject().apply { put("user_id", userId.toIntOrNull() ?: userId) }.toString().toByteArray()) }; conn.responseCode
                }
                loadHotspots()
            } catch (e: Exception) {}
        }
    }

    // ── 지금 시간대: 돈되는곳/피할곳 (수입 히트맵 + 배드타임 역산) ──
    var nowIncome by remember { mutableStateOf(-1) }
    var nowGap by remember { mutableStateOf(-1) }
    var incomeRank by remember { mutableStateOf(0f) }   // 0~1 (현재 시간대 수입의 상대 순위)
    var worstZone by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val cal = java.util.Calendar.getInstance()
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1
        val hr = cal.get(java.util.Calendar.HOUR_OF_DAY)
        withContext(Dispatchers.IO) {
            try {
                val cells = JSONObject((URL("$server/api/stats/income-heatmap/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as java.net.HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }.inputStream.bufferedReader().use { it.readText() }).optJSONArray("cells")
                var cur = 0; var mx = 1
                for (i in 0 until (cells?.length() ?: 0)) { val o = cells!!.getJSONObject(i); val inc = o.optInt("income"); if (inc > mx) mx = inc; if (o.optInt("dow") == dow && o.optInt("hour") == hr) cur = inc }
                nowIncome = cur; incomeRank = if (mx > 0) cur.toFloat() / mx else 0f
            } catch (e: Exception) {}
            try {
                val dz = JSONObject((URL("$server/api/stats/deadzones/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as java.net.HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }.inputStream.bufferedReader().use { it.readText() })
                val bt = dz.optJSONArray("badTimes")
                for (i in 0 until (bt?.length() ?: 0)) { val o = bt!!.getJSONObject(i); if (o.optInt("dow") == dow && o.optInt("hour") == hr) { nowGap = o.optInt("avg_gap"); break } }
                val bz = dz.optJSONArray("badZones")
                if (bz != null && bz.length() > 0) worstZone = bz.getJSONObject(0).optString("area")
            } catch (e: Exception) {}
        }
    }

    // [v32] 효율 레이더 — 공차 기반(radar2): 실차율/순원분 + 목적지 리스크 + hotzone
    var effOcc by remember { mutableStateOf(-1) }
    var effWonMin by remember { mutableStateOf(-1) }
    var effGap by remember { mutableStateOf(0) }
    var destRisk by remember { mutableStateOf<List<Triple<String, Double, Int>>>(emptyList()) }
    // [귀로내비] 귀로 전망 조회 상태
    var roDest by remember { mutableStateOf("") }
    var roLoading by remember { mutableStateOf(false) }
    var roResult by remember { mutableStateOf<JSONObject?>(null) }
    fun rget(path: String): String = (URL("$server$path").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 30000 }.inputStream.bufferedReader().readText()
    // [타이밍 조언] 지금 이 시간의 순수입 분당 + 거리대별 1등 + 앞으로 8시간 전망
    var timing by remember { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(userId) {
        if (userId.isEmpty()) return@LaunchedEffect
        try {
            val txt = withContext(Dispatchers.IO) { (URL("$server/api/timing-advice/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 30000 }.inputStream.bufferedReader().readText() }
            timing = JSONObject(txt)
        } catch (e: Exception) {}
    }
    // [성향별 추천자리] 내 성향(장거리형/회전형)을 진단하고, 그 성향에 맞춰 주변 자리를 정렬해 받는다.
    //  콜은 못 고르지만 '어디서 기다릴지'는 고를 수 있다 — 자리마다 나오는 콜이 완전히 다르기 때문.
    var style by remember { mutableStateOf<JSONObject?>(null) }
    var spots by remember { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(userId) {
        if (userId.isEmpty()) return@LaunchedEffect
        try {
            val t = withContext(Dispatchers.IO) { rget("/api/driver-style/$userId") }
            style = JSONObject(t)
        } catch (e: Exception) {}
    }
    LaunchedEffect(userId, curLat, curLng, style) {
        if (userId.isEmpty() || curLat == 0.0 || curLng == 0.0) return@LaunchedEffect
        val st = style?.optString("style")?.takeIf { it.isNotBlank() && it != "null" } ?: "mixed"
        try {
            val t = withContext(Dispatchers.IO) { rget("/api/spot-profiles/$userId?lat=$curLat&lng=$curLng&km=8&style=$st") }
            spots = JSONObject(t)
        } catch (e: Exception) {}
    }
    var destBasis by remember { mutableStateOf("") }   // [v44] "me"=내 기록 / "all"=전체 기사(폴백). 정직 표기용.
    var hzone by remember { mutableStateOf<List<Pair<String, Double>>>(emptyList()) }
    var hzScope by remember { mutableStateOf(0) }   // 0=전체(지금 시간대) · 1=내 누적 · 2=오늘(내)
    LaunchedEffect(curLat, curLng) {   // [피드백] 위치 도착 시 재조회 → dest-risk도 내 반경 기준으로
        withContext(Dispatchers.IO) {
            try {
                val e = JSONObject(rget("/api/radar/efficiency?user_id=$userId&period=today"))
                effOcc = if (e.isNull("occupancyRate")) -1 else e.optInt("occupancyRate", -1)
                effWonMin = if (e.isNull("wonPerMin")) -1 else e.optInt("wonPerMin", -1)
                effGap = e.optInt("gapMin", 0)
            } catch (ex: Exception) {}
            try {
                fun parseDr(s: String): List<Triple<String, Double, Int>> {
                    val a = JSONObject(s).optJSONArray("rows")
                    return (0 until (a?.length() ?: 0)).map { val o = a!!.getJSONObject(it); Triple(o.optString("dest"), o.optDouble("median_wait_min", 0.0), o.optInt("samples")) }.filter { it.first.isNotBlank() }
                }
                // 내 기록 우선. 얇으면(2곳 미만) 전체 기사로 폴백. (전체 호출은 실패해도 내 기록 유지되게 개별 try)
                // [피드백] 내 위치(lat/lng) 보내 반경 내 하차지만 → 전체 폴백해도 제주 등 타지역 안 섞임.
                val locQ = if (curLat != 0.0 && curLng != 0.0) "lat=$curLat&lng=$curLng" else ""
                var rows = parseDr(rget("/api/radar/dest-risk?user_id=$userId" + (if (locQ.isNotEmpty()) "&$locQ" else "")))
                var basis = "me"
                if (rows.size < 2) { rows = try { parseDr(rget("/api/radar/dest-risk" + (if (locQ.isNotEmpty()) "?$locQ" else ""))) } catch (e: Exception) { emptyList() }; basis = "all" }
                destRisk = rows; destBasis = if (rows.isEmpty()) "" else basis
            } catch (ex: Exception) {}
        }
    }
    // [v34] hotzone은 GPS 확보/변경 시 재조회 — 내 반경(8km) 내 출발 콜만 집계(전국 뒤섞임 방지).
    //  GPS 없을 땐 위치 없이 전국(기존 호환). 있으면 lat/lng로 내 지역 기준.
    LaunchedEffect(curLat, curLng, hzScope) {
        withContext(Dispatchers.IO) {
            try {
                // [레이더 토글] 0=전체(지금 시간대) · 1=내 누적 · 2=오늘(내)
                val hr = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Seoul")).get(java.util.Calendar.HOUR_OF_DAY)
                val qs = StringBuilder("?")
                when (hzScope) {
                    1 -> qs.append("scope=me&user_id=$userId")               // 내 누적
                    2 -> qs.append("scope=me&user_id=$userId&today=1")       // 오늘(내)
                    else -> qs.append("hour=$hr")                            // 전체·지금 시간대
                }
                if (curLat != 0.0 && curLng != 0.0) qs.append("&lat=$curLat&lng=$curLng")
                val a = JSONObject(rget("/api/radar/hotzone$qs")).optJSONArray("rows")
                hzone = (0 until (a?.length() ?: 0)).map { val o = a!!.getJSONObject(it); Pair(o.optString("cell"), o.optDouble("hazard", 0.0)) }.filter { it.first.isNotBlank() }
            } catch (ex: Exception) {}
        }
    }

    val timeBands = listOf("아무때나", "새벽", "오전", "점심", "오후", "저녁", "심야")

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { if (!addBusy) showAdd = false },
            title = { Text("🍜 맛집(좋은 자리) 등록", color = AppTheme.text, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (locMsg.isNotBlank()) locMsg else "지금 있는 자리를 좋은 콜 자리로 저장해요. 이름만 써도 됩니다.", fontSize = 12.sp, color = if (addLat != null) green else muted)
                    OutlinedTextField(value = addName, onValueChange = { addName = it }, label = { Text("이름 (예: 강남역 11번출구)", color = muted) }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    Text("언제 좋아요?", fontSize = 12.sp, color = muted)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        timeBands.forEach { t -> FilterChip(selected = addTime == t, onClick = { addTime = if (addTime == t) "" else t }, label = { Text(t, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) }
                    }
                    OutlinedTextField(value = addNote, onValueChange = { addNote = it }, label = { Text("메모 (선택)", color = muted) }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                }
            },
            confirmButton = { Button(onClick = { saveHotspot() }, enabled = addName.isNotBlank() && !addBusy, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text(if (addBusy) "저장 중" else "저장", color = Color.Black, fontWeight = FontWeight.Bold) } },
            dismissButton = { OutlinedButton(onClick = { if (!addBusy) showAdd = false }) { Text("취소") } },
            containerColor = AppTheme.card
        )
    }

    // [v44 재설계] "손님 내리면 어디 가야 콜 빨리 잡나"를 누르지 않아도 바로 보이게. 지도는 위에 작게, 정보는 아래 항상 표시.
    var showTrack by remember { mutableStateOf(true) }
    val maxHz = (hzone.maxOfOrNull { it.second } ?: 1.0).coerceAtLeast(0.0001)
    Column(Modifier.fillMaxSize().background(AppTheme.bg)) {
        // 헤더 — [상단여백 수정] 간편모드(embedded)에선 SimpleWrap 헤더가 이미 있어 자기 헤더 생략(이중 헤더·큰 공백 방지).
        if (!embedded) {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 44.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("📡 레이더", color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Spacer(Modifier.weight(1f))
                CaptureButton()   // [v92] 수급 화면 캡처 — 근무 배지를 가리지 않게 배지 왼쪽에
                Spacer(Modifier.width(2.dp))
                Box(Modifier.background((if (live) green else muted).copy(alpha = 0.18f), RoundedCornerShape(20.dp)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                    Text(if (live) "🟢 근무중" else "⚪ 대기", color = if (live) green else muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        } else Spacer(Modifier.height(6.dp))

        // 지도 (상단 고정 높이) + 우상단 작은 토글 2개(음성/궤적)
        Box(Modifier.fillMaxWidth().height(240.dp)) {
            DriverMapScreen(userId = userId, onBack = {}, embedded = true, showTrack = showTrack)
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RadarFab("🔊", false) { speakGuide() }
                RadarFab("🧭", showTrack) { showTrack = !showTrack }
            }
        }

        // 정보 (스크롤) — 항상 보임, 버튼 뒤에 안 숨김
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {

            // 요약 스트립: 실차율 · 순원/분 · 공차
            if (effOcc >= 0 || effWonMin >= 0 || effGap > 0) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RadarStat("실차율", if (effOcc >= 0) "${effOcc}%" else "-", green, Modifier.weight(1f))
                    RadarStat("순원/분", if (effWonMin >= 0) String.format("%,d", effWonMin) else "-", accent, Modifier.weight(1f))
                    RadarStat("공차", if (effGap > 0) "${effGap}분" else "-", muted, Modifier.weight(1f))
                }
            }

            // ★ HERO — 손님 내리면 콜 빨리 잡히는 곳 (레이더의 존재 이유)
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("🎯 손님 내리면 — 콜 빨리 잡히는 곳", color = AppTheme.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    if (destRisk.isNotEmpty()) {
                        Text(when (destBasis) { "me" -> "📍 내 운행 기록 기준"; "mix" -> "📍 내 기록 + 전체 기사 종합"; else -> "📍 전체 기사 기준 · 기사 늘수록 정확해져요" }, color = muted, fontSize = 10.sp)
                        destRisk.take(5).forEach { (d, m, n) ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(d, color = AppTheme.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                Text("약 ${m.toInt()}분 · ${n}건", color = if (m <= 8) green else if (m >= 20) red else accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Text("숫자 = 그 동네에 내리면 다음 콜까지 평균 대기(짧을수록 좋음)", color = muted, fontSize = 10.sp)
                    } else {
                        Text("운행이 더 쌓이면 '어디 내리면 콜 빨리 잡히는지'를 알려드려요.", color = muted, fontSize = 12.sp)
                    }
                }
            }

            // [성향별 추천자리] 🎯 내 성향에 맞는 대기 자리 — 자리마다 나오는 콜이 완전히 다르다.
            //  (2터미널은 장거리 81%, 구로동은 0%. 콜은 못 고르지만 자리는 고를 수 있다)
            spots?.let { sp ->
                if (!sp.optBoolean("locked")) {
                    val arr = sp.optJSONArray("spots")
                    if (arr != null && arr.length() > 0) Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val stLabel = style?.optString("styleLabel")?.takeIf { it.isNotBlank() && it != "null" } ?: ""
                            val myStyle = sp.optString("style")
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("🎯 내 주변 자리 — 어떤 콜이 나오나", color = AppTheme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                if (stLabel.isNotEmpty()) Text(stLabel, color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(when (myStyle) {
                                "long" -> "장거리형 기준 정렬 — 장거리가 자주 터지는 자리 순"
                                "rotate" -> "회전형 기준 정렬 — 짧게 여러 번 돌기 좋은 자리 순"
                                else -> "분당 수익이 높은 자리 순 · 8km 이내"
                            }, color = muted, fontSize = 10.sp)
                            val base = sp.optInt("basePerMin", 0)
                            for (i in 0 until minOf(arr.length(), 5)) {
                                val s = arr.getJSONObject(i)
                                val pm = s.optInt("perMin")
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column {
                                        Text("${if (i == 0) "🥇 " else "     "}${s.optString("name")}", color = if (i == 0) AppTheme.text else muted,
                                            fontSize = 14.sp, fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Normal)
                                        Text("${s.optDouble("km", 0.0)}km · 장거리 ${s.optInt("longPct")}% · 대기 ${s.optDouble("wait", 0.0).toInt()}분 · ${s.optInt("n")}건",
                                            fontSize = 10.sp, color = muted)
                                    }
                                    Text("분당 ${pm}원", color = if (base > 0 && pm >= base) green else accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            if (base > 0) Text("지금 시간대 전체 평균은 분당 ${base}원이에요", color = muted, fontSize = 10.sp)
                        }
                    }
                }
            }

            // [타이밍 조언] ⏱ 지금 이 시간엔 뭐가 유리한가 — 실측상 시간대마다 1등이 뒤집힌다.
            //  (심야·퇴근엔 초단거리, 출근·낮·밤엔 장거리가 분당수익 1등) 콜은 못 고르지만 '언제 붙어있을지'는 고를 수 있다.
            timing?.let { tm ->
                if (!tm.optBoolean("locked")) Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val pm = tm.optInt("perMin", 0); val avg = tm.optInt("allAvg", 0); val vs = tm.optInt("vsAvgPct", 0)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("⏱ 지금 ${tm.optInt("hour", 0)}시 — 이 시간의 벌이", color = AppTheme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            if (pm > 0) Text("분당 ${pm}원", color = if (vs >= 15) green else if (vs <= -15) red else accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        if (pm > 0) {
                            Text("${tm.optString("basis")} 기준 · 전체 평균 ${avg}원 대비 ${if (vs > 0) "+" else ""}${vs}%  (연료비 뺀 순수입)", color = muted, fontSize = 10.sp)
                            // 지금 시간대 거리대별 1등 — "장거리를 타라"가 아니라 "지금은 이게 유리하다"
                            val bs = tm.optJSONArray("bands")
                            if (bs != null && bs.length() > 0) {
                                Spacer(Modifier.height(2.dp))
                                for (i in 0 until minOf(bs.length(), 4)) {
                                    val b = bs.getJSONObject(i)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${if (i == 0) "🥇 " else "     "}${b.optString("band")}", color = if (i == 0) accent else muted, fontSize = 13.sp, fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Normal)
                                        Text("분당 ${b.optInt("perMin")}원 · 대기 ${b.optDouble("wait", 0.0).toInt()}분", color = if (i == 0) AppTheme.text else muted, fontSize = 12.sp)
                                    }
                                }
                            }
                            Text(tm.optString("advice"), color = if (vs <= -15) red else AppTheme.text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            // 앞으로 8시간 — 언제 좋아지고 언제 접을지
                            val nx = tm.optJSONArray("next")
                            if (nx != null && nx.length() > 0) {
                                Spacer(Modifier.height(2.dp))
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    for (i in 0 until nx.length()) {
                                        val f = nx.getJSONObject(i); val v = f.optInt("perMin", 0)
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text("${f.optInt("hour")}시", color = muted, fontSize = 10.sp)
                                            Text(if (v > 0) "$v" else "·", color = if (v >= pm) green else if (v > 0 && v < pm * 0.7) red else muted,
                                                fontSize = 12.sp, fontWeight = if (v >= pm) FontWeight.Bold else FontWeight.Normal)
                                        }
                                    }
                                }
                                val drop = tm.optJSONObject("dropAt"); val peak = tm.optJSONObject("peak")
                                if (drop != null) Text("⚠️ ${drop.optInt("hour")}시부터 분당 ${drop.optInt("perMin")}원으로 떨어져요 — 그 전에 정리하는 게 나아요", color = red, fontSize = 11.sp)
                                else if (peak != null && peak.optInt("perMin") > pm) Text("📈 ${peak.optInt("hour")}시가 분당 ${peak.optInt("perMin")}원으로 가장 좋아요", color = green, fontSize = 11.sp)
                            }
                        } else Text("이 시간대는 아직 표본이 부족해요 — 기록이 쌓이면 열려요", color = muted, fontSize = 12.sp)
                    }
                }
            }

            // [귀로내비] 🧭 귀로 전망 — 목적지 동네 입력 → 이 시간대 복귀 대기 + 인근 더 나은 동네
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("🧭 귀로 전망 — 거기 가면 복귀 콜은?", color = AppTheme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = roDest, onValueChange = { roDest = it }, placeholder = { Text("동네 이름 (예: 인계동)", fontSize = 12.sp, color = muted) },
                            singleLine = true, modifier = Modifier.weight(1f), textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = AppTheme.text))
                        Button(onClick = {
                            val d = roDest.trim(); if (d.isEmpty()) return@Button
                            roLoading = true; roResult = null
                            scope.launch {
                                try {
                                    // [지방 존중] 기사 현재 좌표 동봉 → 동명 동네는 내 반경 우선, 표본 부족 폴백도 주변 40km 평균
                                    val rq = if (curLat != 0.0) "&rlat=$curLat&rlng=$curLng" else ""
                                    val o = withContext(Dispatchers.IO) { JSONObject(rget("/api/return-outlook/$userId?dest=" + java.net.URLEncoder.encode(d, "UTF-8") + rq)) }
                                    roResult = o
                                } catch (e: Exception) { roResult = null } finally { roLoading = false }
                            }
                        }, colors = ButtonDefaults.buttonColors(containerColor = accent), shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(horizontal = 14.dp)) { Text("조회", color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    }
                    if (roLoading) Text("계산 중…", color = muted, fontSize = 11.sp)
                    roResult?.let { o ->
                        if (o.optBoolean("locked")) {
                            Text(if (o.optString("reason") == "outskirt") "🔒 시외 전망은 시외 운행 기록이 있어야 열려요 (최근 30일 ${o.optInt("have",0)}/${o.optInt("need",2)}건)"
                                 else "🔒 최근 7일 운행 ${o.optInt("need",5)}건 기록되면 열려요 (지금 ${o.optInt("have",0)}건)", color = muted, fontSize = 12.sp)
                        } else {
                            val gap = o.optDouble("avgGap", -1.0); val smp = o.optInt("sample", 0)
                            // [유저지시⑩] 같은 동+시간대 데이터 있으면 그 수치, 없으면 '없다'고 정직하게.
                            //  단, 주변 3km 추천(1·2순위)은 데이터 없어도 보여준다 — 실측 있는 동네만 오므로 안전.
                            if (gap > 0) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column {
                                        Text(o.optString("dest"), color = AppTheme.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                        val rg = o.optString("region", "")
                                        if (rg.isNotBlank()) Text(rg, color = muted, fontSize = 10.sp)
                                    }
                                    Text("복귀 평균 ${gap.toInt()}분", color = if (gap <= 10) green else if (gap >= 25) red else accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                }
                                Text("이 시간대 · 표본 ${smp}건", color = muted, fontSize = 10.sp)
                                // [분당수익 관점] '대기 N분'만 보면 장거리를 말리는 정보가 된다.
                                //  실측상 장거리는 대기를 다 물려도 시간당이 더 높다(30km+ 613원 vs 2~5km 367원).
                                //  그래서 '거기까지 가는 데 걸리는 시간 + 대기'로 나눈 분당을 같이 보여준다.
                                timing?.let { tm ->
                                    val bands = tm.optJSONArray("bands")
                                    val longBand = if (bands != null) (0 until bands.length()).map { bands.getJSONObject(it) }
                                        .firstOrNull { it.optString("band") == "20km+" } else null
                                    val shortPm = if (bands != null) (0 until bands.length()).map { bands.getJSONObject(it) }
                                        .filter { it.optString("band") != "20km+" }.map { it.optInt("perMin") }
                                        .filter { it > 0 }.average().takeIf { !it.isNaN() }?.toInt() ?: 0 else 0
                                    if (longBand != null && shortPm > 0) {
                                        val lp = longBand.optInt("perMin")
                                        val diff = if (shortPm > 0) ((lp - shortPm) * 100.0 / shortPm).toInt() else 0
                                        Spacer(Modifier.height(2.dp))
                                        Text("이 시간대 장거리 분당 ${lp}원 · 단거리 ${shortPm}원", color = AppTheme.text, fontSize = 12.sp)
                                        Text(if (diff > 0) "→ 대기 ${gap.toInt()}분을 물려도 장거리가 ${diff}% 유리해요"
                                             else "→ 지금은 단거리 회전이 ${-diff}% 유리한 시간대예요",
                                            color = if (diff > 0) green else accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            } else if (o.optBoolean("notfound")) {
                                // [2026-11-12] 못 찾은 것과 데이터가 없는 것은 다른 답이다.
                                //  예전엔 둘 다 '데이터 없음'으로 뭉개고 **내 주변** 동네를 추천했다(정자역→능동·도곡동).
                                Text("'${o.optString("asked", o.optString("dest"))}' 을(를) 못 찾았어요 — 동네 이름이나 역 이름으로 다시 해보세요", color = red, fontSize = 12.sp)
                            } else Text("${o.optString("dest")} — 이 시간대 데이터가 아직 없어요 (다녀오시면 쌓입니다)", color = muted, fontSize = 12.sp)
                            val nb = o.optJSONArray("nearby")
                            if (nb != null && nb.length() > 0) {
                                Text(if (gap > 0) "근처 더 나은 곳" else "대신 근처(3km) 실측 추천", color = muted, fontSize = 11.sp)
                                for (i in 0 until nb.length()) { val e = nb.getJSONObject(i)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${i + 1}순위 ${e.optString("name")} · ${e.optDouble("km",0.0)}km", color = AppTheme.text, fontSize = 13.sp)
                                        Text("${e.optDouble("gap",0.0).toInt()}분", color = green, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 🔥 콜 많은 동네 + [오늘 / 내 누적 / 전체] 토글 (막대로 직관화)
            run {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("🔥 콜 많은 동네", color = AppTheme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        // [지도필터로 이동] 오늘/내누적/전체 토글 제거 → 지도 위 버튼(오늘/30k/50k)으로 통합.
                        Text("지금 시간대 · 이 근처 · 전체 기사(기사 늘수록 정확)", color = muted, fontSize = 10.sp)
                        if (hzone.isEmpty()) {
                            Text("이 조건엔 아직 데이터가 없어요", color = muted, fontSize = 12.sp)
                        } else {
                            hzone.take(6).forEach { (c, hz) ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(c, color = AppTheme.text, fontSize = 14.sp, modifier = Modifier.width(90.dp))
                                    Box(Modifier.weight(1f).height(12.dp).background(AppTheme.surface2, RoundedCornerShape(6.dp))) {
                                        Box(Modifier.fillMaxHeight().fillMaxWidth((hz / maxHz).toFloat().coerceIn(0.06f, 1f)).background(green, RoundedCornerShape(6.dp)))
                                    }
                                }
                            }
                            Text("막대가 길수록 콜이 잘 잡히는 동네예요", color = muted, fontSize = 10.sp)
                        }
                    }
                }
            }

            // 지금 시간대 흐름 (간단)
            if (nowIncome > 0 || worstZone.isNotBlank()) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val head = when {
                            incomeRank >= 0.66f -> "🟢 지금은 벌이 좋은 시간대"
                            nowGap in 60..999 -> "🟠 지금은 공차가 길 수 있어요"
                            else -> "지금 시간대 흐름"
                        }
                        Text(head, color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        if (nowGap in 1..999) Text("이 시간대 평균 공차 ${nowGap}분", color = muted, fontSize = 12.sp)
                        if (worstZone.isNotBlank()) Text("⚠️ ${worstZone} 쪽에 내리면 다음 콜까지 오래 걸려요", color = red.copy(alpha = 0.85f), fontSize = 11.sp)
                    }
                }
            }

            // 🍜 내 맛집(좋은 자리) — 등록 + 목록
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("🍜 내 맛집(좋은 자리)", color = AppTheme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Button(onClick = { captureLoc(); showAdd = true }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), shape = RoundedCornerShape(9.dp), colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("➕ 지금 자리", color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    }
                    if (hotspots.isEmpty() && hsLoading) {
                        Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(color = accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(8.dp)); Text("불러오는 중…", fontSize = 12.sp, color = muted) }
                    } else if (hotspots.isEmpty()) {
                        Text("몸으로 아는 좋은 자리를 등록해두면 그 근처에서 알려줘요.", fontSize = 12.sp, color = muted)
                    } else {
                        hotspots.forEach { h ->
                            Box(Modifier.fillMaxWidth().background(AppTheme.surface2, RoundedCornerShape(10.dp)).clickable { delHotspot(h.id) }.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Column {
                                    Text((if (h.hasLoc) "📍 " else "") + h.name, color = AppTheme.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                    val sub = listOfNotNull(h.timeBand.ifBlank { null }, h.note.ifBlank { null }).joinToString(" · ")
                                    if (sub.isNotBlank()) Text(sub, color = muted, fontSize = 10.sp)
                                }
                            }
                        }
                        Text("항목을 누르면 삭제돼요", fontSize = 9.sp, color = muted)
                    }
                }
            }

            // 🎯 내 데이터 레이더 (내 기록 기반, 있을 때만)
            if (pPersonalized && pOrigins.isNotEmpty()) {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (pNearby) "🎯 내 근처 · 이 시간대 내가 콜 잘 잡은 곳" else "🎯 이 시간대 내가 콜 잘 잡은 곳", color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        pOrigins.take(4).forEach { s ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("· ${s.name}" + (if (s.dist >= 0) "  ${s.dist}km" else ""), color = if (s.dist in 0.0..3.0) green else AppTheme.text, fontSize = 13.sp)
                                Text("${s.cnt}콜", color = green, fontSize = 12.sp)
                            }
                        }
                        if (pHours.isNotEmpty()) { val top = pHours.first(); Text("내가 제일 잘 버는 시간: ${top.first}시", color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

// [v44] 레이더 요약 스탯 칩
@Composable
private fun RadarStat(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier.background(AppTheme.card, RoundedCornerShape(12.dp)).padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = color, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text(label, color = Color(0xFF9CA3AF), fontSize = 10.sp)
    }
}

// [v24] 지도 위 좌측 플로팅 버튼 (누르면 해당 정보 오버레이)
@Composable
private fun RadarFab(icon: String, active: Boolean, onClick: () -> Unit) {
    val accent = Color(0xFFF5A623)
    Box(
        Modifier.size(46.dp)
            .background(if (active) accent else AppTheme.card, RoundedCornerShape(23.dp))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) { Text(icon, fontSize = 20.sp) }
}
