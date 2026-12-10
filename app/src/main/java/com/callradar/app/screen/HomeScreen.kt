// ===== HomeScreen v5 (2026-07-13) =====
// v5: 월누적 카드를 접기/펼치기 월급명세서로 개조 - 헤더에 예상 실수령 크게, 펼치면 계산내역
// v4: 만근일 버그수정(오늘날짜→설정값 work_days), 홈에 만근일 표시, 사납금=일사납×만근일
// v3: 자동 새로고침 - 화면복귀(ON_RESUME)시 즉시갱신 + 15초 백업. "운행끝나고 앱열면 바로 반영"
// v2: 월누적 카드 기사유형 분기 (법인=사납금 별도줄, 개인=사업지출만)
package com.callradar.app.screen

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.callradar.app.WorkSessionService
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

private val SERVER_URL: String get() = Config.SERVER_URL

// [v24] 자가치유 GET — 토큰이 stale/불일치라 403/401 나면 토큰 비우고 무토큰으로 1회 재시도.
//  (특정 유저가 '서버 연결 실패' 지속되던 문제: 페어링/계정전환 후 남은 토큰↔user_id 불일치 → 403)
private fun getWithSelfHeal(prefs: android.content.SharedPreferences, urlStr: String, ctx: android.content.Context? = null): String {
    fun open(withToken: Boolean): java.net.HttpURLConnection {
        val c = java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 40000   // [v25] 콜드스타트(서버 깨어남) 대비 넉넉히
        if (withToken) com.callradar.app.Auth.tok?.let { if (it.isNotBlank()) c.setRequestProperty("Authorization", "Bearer $it") }
        return c
    }
    var lastErr: Exception? = null
    repeat(3) { attempt ->   // [v25] 콜드스타트/일시장애 자동 재시도
        try {
            var conn = open(true)
            var code = conn.responseCode
            if ((code == 401 || code == 403) && !com.callradar.app.Auth.tok.isNullOrBlank()) {
                try { conn.disconnect() } catch (e: Exception) {}
                // [보안 2026-08-28] 예전엔 토큰을 지우고 **무토큰으로** 재시도했다.
                //  서버가 무토큰을 통과시키던 시절의 복구책인데, 그 통과가 곧 IDOR 구멍이었다.
                //  서버에서 그걸 막는 순간 이 코드는 '토큰만 지우고 영구 로그아웃'이 된다.
                //  이제 기기 식별자로 조용히 재발급받아 다시 시도한다. 실패해도 토큰은 지우지 않는다.
                if (ctx != null && com.callradar.app.Auth.reissue(ctx, prefs)) {
                    conn = open(true); code = conn.responseCode
                }
            }
            if (code in 200..299) return conn.inputStream.bufferedReader().readText()
            throw java.io.IOException("HTTP $code")
        } catch (e: Exception) {
            lastErr = e
            // SSL(폰 시계)·DNS는 재시도해도 소용없음 → 즉시 던져 정확히 안내
            if (e is javax.net.ssl.SSLException || e is java.net.UnknownHostException) throw e
            if (attempt < 2) try { Thread.sleep(1500L * (attempt + 1)) } catch (ie: InterruptedException) {}
        }
    }
    throw lastErr ?: java.io.IOException("unknown")
}

data class Badge(val emoji: String, val name: String)
data class LevelInfo(val level: Int, val title: String, val next: Int)
data class HomeProfile(
    val nickname: String, val points: Int, val totalTrips: Int,
    val levelInfo: LevelInfo, val badges: List<Badge>,
    val guildName: String, val myRank: Int, val monthFare: Int,
    val carNumber: String, val employeeId: String, val workType: String,
    val driverType: String, val companyName: String,
    val monthCash: Int = 0, val monthCard: Int = 0, val monthTip: Int = 0
)
data class RecentTrip(val id: Int, val origin: String, val destination: String, val fare: Int, val platform: String, val time: String)
data class PlatformStat(val platform: String, val count: Int, val totalFare: Int)

// [v20] 홈 Tier0 이벤트 카드 — 서버 공식데이터(축제 등) 지역·카테고리 필터 요약 + AI 비서 게이트
@Composable
private fun EventHomeCard(prefs: android.content.SharedPreferences, refreshKey: Int, card: Color, accent: Color, muted: Color) {
    var events by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var regionCsv by remember { mutableStateOf(prefs.getString("event_regions", "") ?: "") }
    LaunchedEffect(refreshKey, regionCsv) {
        loading = true
        val regionList = ArrayList<JSONObject>(); val allList = ArrayList<JSONObject>()
        try {
            val json = withContext(Dispatchers.IO) {
                val conn = (URL("$SERVER_URL/api/events?days=45").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000 }
                conn.inputStream.bufferedReader().use { it.readText() }
            }
            val arr = JSONArray(json)
            val sel = regionCsv.split(",").filter { it.isNotBlank() }
            val off = (prefs.getString("event_off_cats", "") ?: "").split(",").filter { it.isNotBlank() }
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val cat = e.optString("category"); val area = e.optString("area")
                if (off.contains(cat)) continue
                allList.add(e)
                if (sel.isEmpty() || sel.any { area.contains(it) || it.contains(area) }) regionList.add(e)
            }
        } catch (e: Exception) { }
        events = if (regionList.isNotEmpty()) regionList else allList  // 지역에 없으면 전국 폴백
        loading = false
    }
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(12.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("📅 내 지역 수요 정보", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = accent, modifier = Modifier.padding(bottom = 6.dp))
            // [v21] 내 권역 선택 (서울 기사가 전남/울산 안 보게) — 저장·즉시 반영. 아무것도 안 켜면 전국.
            Row(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                val selSet = regionCsv.split(",").filter { it.isNotBlank() }.toSet()
                listOf("서울", "경기", "인천", "부산", "대구", "대전").forEach { r ->
                    FilterChip(selected = selSet.contains(r), onClick = {
                        val ns = if (selSet.contains(r)) selSet - r else selSet + r
                        regionCsv = ns.joinToString(","); prefs.edit().putString("event_regions", regionCsv).apply()
                    }, label = { Text(r, fontSize = 10.sp) }, modifier = Modifier.height(30.dp))
                }
            }
            if (loading) {
                Text("불러오는 중…", fontSize = 12.sp, color = muted)
            } else if (events.isEmpty()) {
                Text("표시할 이벤트가 없어요 (더보기 → 이벤트에서 설정)", fontSize = 12.sp, color = muted)
            } else {
                events.take(3).forEach { e ->
                    val title = e.optString("title"); val area = e.optString("area"); val start = e.optString("start_at").take(10)
                    val areaTxt = if (area.isNotBlank() && area != "null") area else ""
                    // [v21] 유형별 파장/입항 예상 시각 (크루즈=입항시각, 스포츠 3h, 공연 2.5h) → 그 시간 그 지역 콜↑
                    val cat = e.optString("category")
                    val durMin = when (cat) { "크루즈" -> 0; "야구", "스포츠" -> 180; else -> 150 }
                    val paLabel = if (cat == "크루즈") "입항" else "파장"
                    // [v22] start_at에 실제 공연 시각이 없고 날짜만(자정) 있으면, 유형별 통상 시작시각으로 대체 → 파장 현실화(구라 방지: ≈근사치)
                    val rawStart = e.optString("start_at")
                    val noRealTime = !rawStart.contains("T") || rawStart.substringAfter("T").startsWith("00:00")
                    val paTime = try {
                        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.KOREA); sdf.timeZone = TimeZone.getTimeZone("UTC")
                        val d = sdf.parse(rawStart.take(19))!!
                        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")); cal.time = d
                        if (noRealTime && cat != "크루즈") {
                            // 통상 공연 시작(KST): 야구/스포츠 18:30, 그 외(콘서트/뮤지컬/페스티벌/공연) 19:00
                            val (sh, sm) = if (cat in listOf("야구", "스포츠")) 18 to 30 else 19 to 0
                            cal.set(Calendar.HOUR_OF_DAY, sh); cal.set(Calendar.MINUTE, sm)
                        }
                        cal.add(Calendar.MINUTE, durMin)
                        SimpleDateFormat("HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(cal.time)
                    } catch (ex: Exception) { "" }
                    val big = cat in listOf("야구", "콘서트", "스포츠", "크루즈")  // 규모 큰 게 확실한 것만(축제는 천차만별→표기 안 함, 구라 방지)
                    Text("• $title", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = AppTheme.text, maxLines = 2)
                    Text("   $areaTxt · $start" + (if (paTime.isNotEmpty()) " · ≈$paLabel $paTime" else "") + (if (big) " · 대형(수천명↑) 콜↑" else ""), fontSize = 13.sp, color = muted, modifier = Modifier.padding(bottom = 8.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("🤖 AI 비서 준비 중 · 데이터가 쌓이면 맞춤 추천이 켜집니다", fontSize = 11.sp, color = muted)
        }
    }
}

// [v21] 홈 상단 오늘 브리핑 한 줄 (온/오프: card_brief). 매일 보이는 재방문 훅.
/* 홈 브리핑 한 줄 — 2026-08-31 전면 교체
 *
 * ★ 예전에 뭐라고 했나
 *     "오늘은 토요일 · 지금 강남구 콜↑ · DDP 마라톤 수요예상"
 *   ① "오늘은 토요일" — 기사도 안다. 정보량 0
 *   ② "강남구 콜↑" 은 /api/demand = **전체 기사 집계**라 인천에서 뛰는 기사에게도 강남이 떴다
 *   ③ 행사는 대표 지적대로 쓸모없는 게 대부분("큰 이벤트만 있으면 되는데 수두룩하다")
 *   그리고 결정적으로 **내 얘기가 한 조각도 없었다.** 홈 위에 매출·콜수·순수익 숫자는 있는데
 *   그게 잘하고 있는 건지를 말해주는 문장이 없었다. 숫자만 있고 판단이 없었다.
 *
 * ★ 이제 내 기록만 쓴 두 줄을 서버(/api/home-brief)가 통째로 만들어 내려준다.
 *     목요일 이 시간 평소 182,000원 · 오늘 54,000원 (128,000원 뒤)
 *     남은 시간 중 19~21시가 최고 (시간당 32,000원)
 *   판단(표본 게이트·영업일 축·시간대 계산)이 전부 서버에 있어야 앱을 다시 안 뽑고 고칠 수 있다.
 *
 * ★ 덤으로 홈이 빨라진다. 예전엔 /api/demand + /api/events 두 번을 불렀는데 이제 한 번이다.
 *   행사는 없어지지 않는다 — 바로 아래 EventHomeCard 가 따로 보여준다.
 */
@Composable
private fun HomeBriefCard(userId: String, refreshKey: Int, card: Color, accent: Color, muted: Color, onBrief: (String) -> Unit = {}) {
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    var kindShown by remember { mutableStateOf("") }   // 탭 로그에 어떤 줄이 떠 있었는지 같이 보낸다
    val briefCtx = LocalContext.current
    val briefPrefs = briefCtx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
    LaunchedEffect(refreshKey, userId) {
        if (userId.isBlank()) return@LaunchedEffect
        // 영업일 시작시각(옵트인, 기본 0). 야간 기사는 자정을 넘겨 일해서 시계시각으로 자르면 하루가 두 동강 난다.
        val sh = briefPrefs.getInt("day_start_hour", 0)
        val got = withContext(Dispatchers.IO) {
            try {
                val o = JSONObject((URL("$SERVER_URL/api/home-brief/$userId?startHour=$sh").openConnection().apply {
                    com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") }
                } as HttpURLConnection).apply { connectTimeout = 7000; readTimeout = 12000 }.inputStream.bufferedReader().use { it.readText() })
                val arr = o.optJSONArray("lines")
                (0 until (arr?.length() ?: 0)).mapNotNull { i -> arr?.optString(i)?.takeIf { it.isNotBlank() } }
            } catch (_: Exception) { emptyList() }   // 실패하면 카드가 조용히 사라진다(가짜 문장 금지)
        }
        lines = got
        onBrief(got.joinToString(". "))
        /* [2026-09-02] 브리핑이 **실제로 떴는지**를 잰다.
         *  60일 사용현황에서 인사이트가 한 줄도 안 나왔던 건 안 쓴 게 아니라 안 재고 있었기 때문이다.
         *  같은 실수를 이 카드에서 반복하지 않는다 — 홈은 615명이 하루 26.6번 보는 유일한 화면이라
         *  여기 뜨는지 여부가 이번 개편의 성패 그 자체다.
         *  meta 로 어떤 줄이 떴는지 구분한다: pace(평소 페이스) / band(최고 시간대) / wait(아직 표본 부족) */
        val kind = when {
            got.isEmpty() -> "none"
            got.any { it.contains("쌓이면") } -> "wait"
            got.size >= 2 -> "pace+band"
            got[0].contains("평소") -> "pace"
            else -> "band"
        }
        kindShown = kind
        com.callradar.app.Telemetry.log(briefCtx, "home_brief_shown", "home", ok = got.isNotEmpty(), meta = kind)
    }
    if (lines.isNotEmpty()) {
        /* [2026-09-02] 카드를 눌러 인사이트로 들어간다.
         *
         *  왜: 60일 사용현황에서 홈은 615명이 1인당 26.6회로 압도적 1위인데, 분석 2.0회·랭킹 2.2회처럼
         *  메뉴 안쪽은 전부 '한 번 열고 끝'이다. 인사이트는 계측조차 없어 한 줄도 안 찍혔다.
         *  기능이 부족해서가 아니라 **가는 길이 없어서**다. 홈에서 이 카드가 유일하게 매일 읽히는
         *  '내 얘기'이므로, 여기가 인사이트로 가는 자연스러운 입구다.
         *  탭 로그(`home_brief_tap`)로 노출 대비 진입률을 잰다 — 노출만 재면 효과를 못 가른다. */
        Card(modifier = Modifier.fillMaxWidth()
                .clickable {
                    com.callradar.app.Telemetry.log(briefCtx, "home_brief_tap", "home", meta = kindShown)
                    try { com.callradar.app.InsightsActivity.start(briefCtx) } catch (e: Exception) {}
                },
            colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(12.dp)) {
            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                Text("🔊", fontSize = 16.sp); Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    lines.forEachIndexed { i, t ->
                        Text(t, fontSize = 12.sp, color = if (i == 0) AppTheme.text else muted, lineHeight = 17.sp)
                        if (i == 0 && lines.size > 1) Spacer(Modifier.height(3.dp))
                    }
                    Spacer(Modifier.height(5.dp))
                    Text("자세히 보기 ›", fontSize = 11.sp, color = accent, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun HomeScreen(nickname: String, userId: String, refreshKey: Int, onLogout: () -> Unit, onOpenSettings: () -> Unit = {}, onNavTab: (Int) -> Unit = {}, onNavMore: (String) -> Unit = {}, onToggleFloating: (Boolean) -> Unit = {}, isOverlayGranted: () -> Boolean = { false }, onToggleNotifCapture: (Boolean) -> Unit = {}, isNotifAccessGranted: () -> Boolean = { false }) {
    val bg = AppTheme.bg; val card = AppTheme.card; val accent = Color(0xFFF59E0B)
    val green = Color(0xFF10B981); val red = Color(0xFFEF4444); val muted = Color(0xFF6B7280)
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
    // [v21] 출근 시 브리핑 음성 낭독 (voice_on일 때만)
    var homeBrief by remember { mutableStateOf("") }
    var homeTts by remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { st -> if (st == TextToSpeech.SUCCESS) engine?.language = Locale.KOREAN }
        homeTts = engine
        onDispose { engine?.stop(); engine?.shutdown() }
    }
    var goalFare by remember { mutableStateOf(prefs.getInt("goal_fare", 300000)) }
    // [v21] 익명 사용성 텔레메트리 (자기진화 루프) — 옵트아웃 시 미전송
    LaunchedEffect(Unit) { com.callradar.app.Telemetry.log(context, "open_app", "home") }
    var salaryExpanded by remember { mutableStateOf(false) }  // [v5] 월급명세서 접기/펼치기
    var dailySanap by remember { mutableStateOf(prefs.getInt("daily_sanap", 0)) }
    val driverType = prefs.getString("driver_type", "personal") ?: "personal"
    val workDaysSetting = prefs.getInt("work_days", 26)
    // [2026-08-29] 하루 연료비는 이제 **실제 주유 지출에서 계산**된 값을 먼저 쓴다(서버 /api/today fuelDaily).
    //  예전엔 기사설정 여섯 칸으로 추정한 lpg_daily_cost 뿐이었는데, 설정을 안 한 기사(대부분)는
    //  연료비 0 으로 잡혀 **순수익이 부풀어** 보였다. 옛 값은 지우지 않고 폴백으로만 둔다.
    var fuelDailyMeasured by remember { mutableStateOf(prefs.getInt("fuel_daily_measured", 0)) }
    /* [2026-11-25] 기사가 직접 정한 값이 있으면 그게 이긴다(0 도 '정했다'로 친다 —
     *  회사가 가스를 대주는 기사는 0 이 맞는 값이다). 안 정했으면 예전처럼 실측. */
    val fuelManualSet = prefs.getInt("fuel_daily_manual", -1)
    val lpgDailyCost = when {
        fuelManualSet >= 0 -> fuelManualSet
        fuelDailyMeasured > 0 -> fuelDailyMeasured
        else -> prefs.getInt("lpg_daily_cost", 0)
    }
    // [v17] daily_expense(일 고정지출) 제거 — 잡지출/영수증으로 일원화. 순수익 계산에서 뺌.
    val feePercent = prefs.getInt("fee_percent", 0)
    var profile by remember { mutableStateOf<HomeProfile?>(null) }
    var todayTrips by remember { mutableStateOf(0) }
    var todayFare by remember { mutableStateOf(0) }
    // [2026-08-28] 시간당 매출의 분모. 서버가 "운행이 있었던 시(hour)의 개수"로 계산해 내려준다.
    var todayActiveHours by remember { mutableStateOf(0) }
    var noFareCount by remember { mutableStateOf(0) }   // [v23] 오늘 금액 미입력 운행 수 (조용한 안전망 배너)
    var recentTrips by remember { mutableStateOf<List<RecentTrip>>(emptyList()) }
    var platformStats by remember { mutableStateOf<List<PlatformStat>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var homeLoaded by remember { mutableStateOf(false) }   // [v22] 최초 로딩 완료 전엔 매출 카드에 스피너(0원/-사납금 깜빡임 방지)
    var showGoalDialog by remember { mutableStateOf(false) }
    // [관리자 게이트] 버전 라벨 탭 → ADMIN_KEY 입력 → 서버검증 → 이 기기 관리자 해금(자동기록 사용 가능)
    var showAdminDialog by remember { mutableStateOf(false) }
    var adminKeyInput by remember { mutableStateOf("") }
    var adminBusy by remember { mutableStateOf(false) }
    // [v43] 계정 기반 관리자/권한 — 서버(users.is_admin/auto_entitled)에서 조회. 카카오 로그인하면 어느 폰에서든 유지.
    var acctAdmin by remember { mutableStateOf(prefs.getBoolean("acct_admin", prefs.getBoolean("is_admin", false))) }
    var acctEntitled by remember { mutableStateOf(prefs.getBoolean("acct_entitled", false)) }
    var entitleTarget by remember { mutableStateOf("") }
    var entitleMsg by remember { mutableStateOf("") }
    var goalInput by remember { mutableStateOf("") }
    var sanapInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var businessExpense by remember { mutableStateOf(0) }
    var personalExpense by remember { mutableStateOf(0) }
    var miscExpense by remember { mutableStateOf(0) }
    var monthWorkedDays by remember { mutableStateOf(0) }   // [v19] 이번 달 실제 매출 있는 날 수 (사납금/가스 차감 기준)
    val scope = rememberCoroutineScope()

    fun calcNetIncome(fare: Int, days: Int, sanapPerDay: Int = dailySanap): Int {
        val sanap = sanapPerDay * days; val lpg = lpgDailyCost * days
        val fee = fare * feePercent / 100; return fare - sanap - lpg - fee
    }

    if (showGoalDialog) {
        AlertDialog(onDismissRequest = { showGoalDialog = false },
            title = { Text("목표 설정", color = AppTheme.text, fontWeight = FontWeight.Bold) },
            text = { Column {
                Text("하루 목표 매출", fontSize = 13.sp, color = muted, modifier = Modifier.padding(bottom = 4.dp))
                OutlinedTextField(value = goalInput, onValueChange = { goalInput = it.filter { c -> c.isDigit() } }, label = { Text("목표 금액 (원)", color = muted) }, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(200000, 300000, 400000, 500000).forEach { amount -> OutlinedButton(onClick = { goalInput = amount.toString() }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text("${amount/10000}만", fontSize = 12.sp) } } }
                Spacer(Modifier.height(10.dp))
                Text("💡 사납금·가스·수수료는 상단 ⚙️기사 설정에서 설정해요", fontSize = 11.sp, color = muted)
            } },
            confirmButton = { Button(onClick = {
                val g = goalInput.toIntOrNull(); if (g != null && g > 0) goalFare = g
                prefs.edit().putInt("goal_fare", goalFare).apply()
                showGoalDialog = false
            }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = Color.Black) } },
            dismissButton = { OutlinedButton(onClick = { showGoalDialog = false }) { Text("취소") } },
            containerColor = AppTheme.card)
    }

    // [관리자 게이트] 자동기록(접근성)은 관리자 해금 기기에서만. 버전 라벨 탭 → 이 다이얼로그 → ADMIN_KEY 서버검증.
    if (showAdminDialog) {
        AlertDialog(
            onDismissRequest = { if (!adminBusy) { showAdminDialog = false; adminKeyInput = ""; entitleMsg = "" } },
            title = { Text(if (acctAdmin) "관리자 (${nickname})" else "관리자 인증", color = AppTheme.text, fontWeight = FontWeight.Bold) },
            text = { Column {
                if (!acctAdmin) {
                    Text("ADMIN_KEY를 넣으면 이 카카오 계정이 관리자로 등록돼요. 이후엔 어느 폰에서든 이 계정으로 로그인만 하면 자동기록을 쓸 수 있어요(기기별 재인증 불필요).", fontSize = 12.sp, color = muted, modifier = Modifier.padding(bottom = 8.dp))
                    OutlinedTextField(value = adminKeyInput, onValueChange = { adminKeyInput = it.trim() }, label = { Text("ADMIN_KEY", color = muted) }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                } else {
                    Text("이 계정은 관리자예요. 테스트 기사에게 자동기록 사용권을 부여/회수할 수 있어요. 대상 기사의 계정 ID(user_id)를 넣으세요.", fontSize = 12.sp, color = muted, modifier = Modifier.padding(bottom = 8.dp))
                    OutlinedTextField(value = entitleTarget, onValueChange = { entitleTarget = it.filter { c -> c.isDigit() } }, label = { Text("대상 계정 ID", color = muted) }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    if (entitleMsg.isNotEmpty()) { Spacer(Modifier.height(6.dp)); Text(entitleMsg, fontSize = 12.sp, color = accent) }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        fun entitle(on: Boolean) {
                            val t = entitleTarget.toIntOrNull() ?: return; adminBusy = true; entitleMsg = ""
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { try {
                                    val json = JSONObject().apply { put("target_user_id", t); put("on", on) }
                                    val conn = (URL("$SERVER_URL/api/admin/entitle").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 10000 }
                                    conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                                    conn.responseCode in 200..299
                                } catch (e: Exception) { false } }
                                adminBusy = false; entitleMsg = if (ok) (if (on) "부여 완료" else "회수 완료") else "실패 · 관리자 권한/ID 확인"
                            }
                        }
                        Button(enabled = !adminBusy && entitleTarget.isNotBlank(), onClick = { entitle(true) }, colors = ButtonDefaults.buttonColors(containerColor = green)) { Text("권한 부여", color = Color.White, fontSize = 13.sp) }
                        OutlinedButton(enabled = !adminBusy && entitleTarget.isNotBlank(), onClick = { entitle(false) }) { Text("회수", color = red, fontSize = 13.sp) }
                    }
                }
            } },
            confirmButton = {
                if (!acctAdmin) Button(enabled = !adminBusy && adminKeyInput.isNotBlank(), onClick = {
                    adminBusy = true
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            try {
                                val json = JSONObject().apply { put("user_id", userId); put("key", adminKeyInput) }
                                val conn = (URL("$SERVER_URL/api/admin/claim").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 8000 }
                                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                                conn.responseCode == 200
                            } catch (e: Exception) { false }
                        }
                        adminBusy = false
                        if (ok) { acctAdmin = true; prefs.edit().putBoolean("acct_admin", true).putBoolean("is_admin", true).apply(); adminKeyInput = ""; android.widget.Toast.makeText(context, "이 계정이 관리자로 등록됨 · 자동기록 사용 가능 (접근성 권한 필요)", android.widget.Toast.LENGTH_LONG).show() }
                        else android.widget.Toast.makeText(context, "키가 올바르지 않아요", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text(if (adminBusy) "확인 중" else "관리자 등록", color = Color.Black, fontWeight = FontWeight.Bold) }
                else TextButton(onClick = { if (!adminBusy) { showAdminDialog = false; entitleMsg = "" } }) { Text("완료", color = accent) }
            },
            dismissButton = { OutlinedButton(onClick = { if (!adminBusy) { showAdminDialog = false; adminKeyInput = ""; entitleMsg = "" } }) { Text("닫기") } },
            containerColor = AppTheme.card)
    }

    // [v43] 계정 플래그(is_admin/auto_entitled) 서버 조회 → 자동기록 토글 노출 결정
    //  [v100] 로직을 AccountFlags 로 옮겼다 — 간편모드도 같은 조회를 해야 하기 때문이다.
    //   (홈에만 있던 탓에 간편모드 유저는 권한이 한 번 꺼지면 영영 복구가 안 됐다.)
    LaunchedEffect(userId, refreshKey) {
        com.callradar.app.AccountFlags.refresh(context, userId)?.let { (ia, ae) ->
            acctAdmin = ia; acctEntitled = ae
        }
    }

    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current

    fun loadHomeData() {
        if (userId.isEmpty()) { isLoading = false; return }
        scope.launch {
            try {
                // [v23] 계정 dayStart 동기화 — 서브폰도 같은 영업일 기준으로 오늘매출 계산되게(today 조회 전에 갱신)
                try { withContext(Dispatchers.IO) { val s = (URL("$SERVER_URL/api/user-settings/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }.inputStream.bufferedReader().readText(); val ds = JSONObject(s).optInt("day_start", prefs.getInt("day_start_hour", 0)); prefs.edit().putInt("day_start_hour", ds).apply() } } catch (e: Exception) {}
                val todayResponse = withContext(Dispatchers.IO) { getWithSelfHeal(prefs, "$SERVER_URL/api/today/$userId?dayStart=${prefs.getInt("day_start_hour", 0)}", context) }
                val todayJson = JSONObject(todayResponse)
                todayTrips = todayJson.optInt("tripCount", 0)
                todayFare = todayJson.optInt("todayFare", 0)
                todayActiveHours = todayJson.optInt("activeHours", 0)
                /* [2026-11-17] 간편홈이 쓰는 캐시를 여기서도 갱신한다.
                 *  간편홈은 열자마자 0원이 깜빡이지 않게 마지막 값을 먼저 보여주는데,
                 *  그 캐시를 간편홈만 쓰고 있었다. 기본홈에서 금액이 바뀌어도 캐시는 그대로라
                 *  간편홈으로 넘어가면 묵은 값이 먼저 떴다 — 같은 앱이 숫자를 다르게 말했다. */
                try {
                    prefs.edit()
                        .putInt("cache_today_fare", todayFare)
                        .putInt("cache_today_nofare", todayJson.optInt("noFareCount", 0))
                        .putLong("cache_today_day", com.callradar.app.BusinessDay.key(context))
                        .apply()
                } catch (e: Exception) {}
                // [2026-08-29] 실측 하루 연료비. 0 이면 아직 만들 수 없다는 뜻이라 덮어쓰지 않는다
                //  (서버가 잠깐 못 주는 것과 '기록이 없다'를 구분할 수 없어서, 있을 때만 갱신한다).
                todayJson.optInt("fuelDaily", 0).let { fd ->
                    if (fd > 0 && fd != fuelDailyMeasured) {
                        fuelDailyMeasured = fd
                        prefs.edit().putInt("fuel_daily_measured", fd).apply()
                    }
                }
                noFareCount = todayJson.optInt("noFareCount", 0)

                val recentArr = todayJson.optJSONArray("recentTrips") ?: JSONArray()
                val rList = mutableListOf<RecentTrip>()
                for (i in 0 until recentArr.length()) {
                    val obj = recentArr.getJSONObject(i)
                    val rawTime = obj.optString("started_at", "")
                    val formattedTime = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val date = sdf.parse(rawTime); val out = SimpleDateFormat("HH:mm", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(date!!) } catch (e: Exception) { "" }
                    rList.add(RecentTrip(obj.getInt("id"), obj.optString("origin", ""), obj.optString("destination", ""), obj.optInt("fare", 0), obj.optString("platform", ""), formattedTime))
                }
                recentTrips = rList

                // [perf] 프로필/플랫폼/지출/근무일 병렬 로드 (순차 4연속 → 동시 실행). 홈 로딩 체감 개선.
                val ymH = SimpleDateFormat("yyyy-MM", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())
                val dshH = prefs.getInt("day_start_hour", 0)
                val profD = async(Dispatchers.IO) { try { (URL("$SERVER_URL/api/profile/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 20000 }.inputStream.bufferedReader().readText() } catch (e: Exception) { null } }
                val platD = async(Dispatchers.IO) { try { (URL("$SERVER_URL/api/stats/platform/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 20000 }.inputStream.bufferedReader().readText() } catch (e: Exception) { null } }
                val expD = async(Dispatchers.IO) { try { (URL("$SERVER_URL/api/expenses/summary/$userId?month=$ymH").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 20000 }.inputStream.bufferedReader().readText() } catch (e: Exception) { null } }
                val dailyD = async(Dispatchers.IO) { try { (URL("$SERVER_URL/api/stats/daily/$userId?month=$ymH&dayStart=$dshH").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 20000 }.inputStream.bufferedReader().readText() } catch (e: Exception) { null } }

                try {
                    val profResponse = profD.await() ?: throw Exception("prof")
                    val pJson = JSONObject(profResponse); val lJson = pJson.optJSONObject("level") ?: JSONObject()
                    val badgeArr = pJson.optJSONArray("badges") ?: JSONArray()
                    val bList = mutableListOf<Badge>(); for (i in 0 until badgeArr.length()) { val b = badgeArr.getJSONObject(i); bList.add(Badge(b.optString("emoji", "🏅"), b.optString("name", ""))) }
                    profile = HomeProfile(
                        pJson.optString("nickname", nickname), pJson.optInt("points", 0), pJson.optInt("totalTrips", 0),
                        LevelInfo(lJson.optInt("level", 1), lJson.optString("title", "신입 기사"), lJson.optInt("nextLevelTrips", 10)),
                        bList, pJson.optString("guildName", ""), pJson.optInt("myRank", 0), pJson.optInt("monthFare", 0),
                        pJson.optString("carNumber", ""), pJson.optString("employeeId", ""), pJson.optString("workType", ""),
                        pJson.optString("driverType", ""), pJson.optString("companyName", ""),
                        pJson.optInt("monthCash", 0), pJson.optInt("monthCard", 0), pJson.optInt("monthTip", 0)
                    )
                } catch (e: Exception) { }

                try {
                    val platResponse = platD.await() ?: throw Exception("plat")
                    val platJson = JSONObject(platResponse)
                    val todayArr = platJson.getJSONArray("today")
                    val platList = mutableListOf<PlatformStat>()
                    for (i in 0 until todayArr.length()) {
                        val obj = todayArr.getJSONObject(i)
                        platList.add(PlatformStat(obj.getString("platform"), obj.getInt("count"), obj.getInt("total_fare")))
                    }
                    platformStats = platList
                } catch (e: Exception) { }

                try {
                    val ym = SimpleDateFormat("yyyy-MM", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())
                    val expResponse = expD.await() ?: throw Exception("exp")
                    val expJson = JSONObject(expResponse)
                    businessExpense = expJson.optInt("business", 0)
                    personalExpense = expJson.optInt("personal", 0)
                    miscExpense = expJson.optInt("misc", 0)
                } catch (e: Exception) { }

                // [v19] 이번 달 실제 근무일 수(매출 있는 날) — 사납금/가스를 그만큼만 차감해 월초 과다 마이너스 방지
                try {
                    val ym2 = SimpleDateFormat("yyyy-MM", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())
                    val dsh = prefs.getInt("day_start_hour", 0)
                    val dailyResp = dailyD.await() ?: throw Exception("daily")
                    val arr = JSONArray(dailyResp)
                    var cnt = 0
                    for (i in 0 until arr.length()) { if (arr.getJSONObject(i).optInt("total_fare", 0) > 0) cnt++ }
                    monthWorkedDays = cnt
                    prefs.edit().putInt("mwd_$ym2", cnt).apply()   // [SEV3] 성공 값 캐시 → 다음 실패 때 0으로 떨어져 월급 과대표시 되는 것 방지
                } catch (e: Exception) {
                    // 로드 실패 시 이번 달 마지막 성공값 유지(없으면 기존값). 0으로 리셋해 사납금 미차감→월급 과대 방지.
                    val ym2 = SimpleDateFormat("yyyy-MM", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())
                    val cached = prefs.getInt("mwd_$ym2", -1); if (cached >= 0) monthWorkedDays = cached
                }

                errorMessage = null
                isLoading = false; homeLoaded = true
            } catch (e: Exception) {
                errorMessage = when {
                    e is javax.net.ssl.SSLException || (e.message?.contains("SSL", true) == true) || (e.message?.contains("cert", true) == true) || (e.message?.contains("trust", true) == true) ->
                        "📅 폰 날짜·시간이 틀린 것 같아요. 설정 > 날짜·시간 > '자동'을 켜주세요. (인증서 오류)"
                    e is java.net.UnknownHostException -> "📶 인터넷 연결을 확인해 주세요."
                    else -> "서버 연결 실패 · ${e.javaClass.simpleName} — 잠시 후 다시 시도돼요"
                }
                isLoading = false; homeLoaded = true
            }
        }
    }

    // 최초 로드 + refreshKey 변경 시
    LaunchedEffect(userId, refreshKey) { loadHomeData() }

    // 화면 복귀(ON_RESUME) 시 자동 갱신 - 탭 전환/네비 갔다 돌아올 때 "운행 끝나고 앱 열면 바로 반영"
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) { loadHomeData() }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 백업: 앱 켜둔 채 있을 때 15초마다 조용히 갱신
    LaunchedEffect(userId) {
        if (userId.isEmpty()) return@LaunchedEffect
        while (true) { kotlinx.coroutines.delay(60000L); loadHomeData() }   // [SEV9] 15s→60s: 데이터·배터리 절약(포그라운드 복귀는 ON_RESUME이 갱신)
    }

    Column(modifier = Modifier.fillMaxSize().background(bg).verticalScroll(rememberScrollState())) {
        // 헤더
        Row(modifier = Modifier.fillMaxWidth().background(card).padding(top = 48.dp, start = 20.dp, end = 20.dp, bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("콜레이더", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = accent)
                    Text("β", fontSize = 11.sp, color = muted)
                    val verLabel = remember { try { val pi = context.packageManager.getPackageInfo(context.packageName, 0); val vc = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode; "v${pi.versionName}·$vc" } catch (e: Exception) { "" } }
                    if (verLabel.isNotBlank()) Text(verLabel, fontSize = 10.sp, color = muted, modifier = Modifier.clickable { showAdminDialog = true })
                }
                /* [2026-11-15] 기사 고유번호(가입 순번)를 아이디 옆에 붙인다.
                 *  대표 지시: "기사들 가입하면은 고유 번호 있잖아. 나는 1번이잖아.
                 *             그것도 자동으로 표기하게 만들자. 아이디 옆에."
                 *  user_id 가 그 번호다 — 서버에서 받아오지 않고 이미 폰에 있는 값을 쓴다. */
                val uidLabel = remember {
                    val u = context.getSharedPreferences("callradar_prefs", android.content.Context.MODE_PRIVATE)
                        .getString("user_id", "") ?: ""
                    if (u.isNotBlank()) "#$u" else ""
                }
                profile?.let { p ->
                    Text(buildString {
                        append(p.nickname)
                        if (uidLabel.isNotEmpty()) append(" $uidLabel")
                        if (p.carNumber.isNotEmpty()) append(" · ${p.carNumber}")
                    }, fontSize = 12.sp, color = muted)
                } ?: Text(buildString {
                    append(nickname); append("님")
                    if (uidLabel.isNotEmpty()) append(" $uidLabel")
                }, fontSize = 12.sp, color = muted)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                // [모드 전환] 홈 상단 원터치 — 간편모드로 (반대편에도 동일 버튼, 언제든 왕복)
                Card(modifier = Modifier.height(36.dp).clickable {
                    context.getSharedPreferences("callradar_prefs", android.content.Context.MODE_PRIVATE).edit().putString("home_mode", "simple").apply()
                    (context as? android.app.Activity)?.recreate()
                }, colors = CardDefaults.cardColors(containerColor = Color(0xFF10B981)), shape = RoundedCornerShape(20.dp)) {
                    Box(modifier = Modifier.fillMaxHeight().padding(horizontal = 10.dp), contentAlignment = Alignment.Center) { Text("⇄ 간편홈", fontSize = 12.sp, color = Color.Black, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                }
                // [v19] 명함(단골 확보) + 기사 설정
                Card(modifier = Modifier.height(36.dp).clickable { com.callradar.app.NameCardActivity.start(context) }, colors = CardDefaults.cardColors(containerColor = Color(0xFF7C3AED)), shape = RoundedCornerShape(20.dp)) {
                    Box(modifier = Modifier.fillMaxHeight().padding(horizontal = 14.dp), contentAlignment = Alignment.Center) { Text("📇 명함", fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold) }
                }
                Card(modifier = Modifier.height(36.dp).clickable { onOpenSettings() }, colors = CardDefaults.cardColors(containerColor = Color(0xFF374151)), shape = RoundedCornerShape(20.dp)) {
                    Box(modifier = Modifier.fillMaxHeight().padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Text("⚙️ 기사설정", fontSize = 12.sp, color = AppTheme.text, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
                }
            }
        }

        // 에러 메시지
        if (errorMessage != null) {
            Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF7F1D1D)), shape = RoundedCornerShape(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(errorMessage!!, fontSize = 12.sp, color = AppTheme.text)
                    TextButton(onClick = { errorMessage = null; isLoading = true }) { Text("재시도", color = accent, fontSize = 12.sp) }
                }
            }
        }

        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            /* ★★ [2026-11-24] 기사 유형·사납금을 **헤더에 상시로** 둔다.
             *
             *  실측(서버, 11/24): 활성 기사 88명 중 **차량유형 미설정 76명(86%), 사납금 0원 65명(74%)**.
             *  725콜을 뛴 기사도 driver_type 이 비어 있었다 — 설정 팝업은 신규에게만 뜨고
             *  기존 기사에게는 한 번도 안 떴다는 뜻이다.
             *
             *  팝업을 또 띄우지 않는다. 팝업은 한 번이고 헤더는 매일이다.
             *  (당근이 '양재2동'을 헤더에 상시 띄우는 것과 같은 자리다 — 그래서 설정이 된다.)
             *  비어 있으면 경고색으로, 채워져 있으면 조용한 회색 한 줄로 둔다. */
            run {
                val needType = driverType.isBlank() || prefs.getString("driver_type", "").isNullOrBlank()
                val needSanap = driverType == "corporate" && dailySanap <= 0
                val label = when {
                    needType -> "기사 유형을 모릅니다 — 누르면 10초"
                    needSanap -> "사납금을 모릅니다 — 순수익이 안 나옵니다"
                    driverType == "corporate" -> "법인 · 사납금 ${String.format("%,d", dailySanap)}원"
                    else -> "개인택시"
                }
                val warn = needType || needSanap
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .background(if (warn) Color(0xFF3A2A12) else AppTheme.surface2, RoundedCornerShape(10.dp))
                        .clickable { onOpenSettings() }
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("🚕", fontSize = 14.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(label, fontSize = 13.sp, color = if (warn) accent else muted,
                        fontWeight = if (warn) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.weight(1f))
                    Text("›", fontSize = 18.sp, color = if (warn) accent else muted)
                }
            }
            /* ★★ [2026-11-27] 자동기록 안내를 **헤더에 상시로** 둔다.
             *
             *  실측(서버 GPS 교차검증, 11/27): 최근 30일 활동 기사 106명 중 **19명(18%)이 '수동'**.
             *  그중 #460은 10월 246건 가운데 106건(43%)이 0원이었다. 좌표는 다 찍혀 있으니
             *  운행은 진짜였다 — 플로팅은 거리를 알아도 **요금은 모른다**. 그런데 그 0원을
             *  "잘못 기록됐다"고 보고 23건을 직접 지웠다. 반쪽짜리로 쓰다가 앱을 못 믿게 된 것이다.
             *
             *  '금액 안 넣은 운행 N건 · 채우기' 배너는 이미 있다. 하지만 그건 **손으로 채우라**는
             *  말이어서, 켜면 저절로 들어온다는 사실을 끝까지 알려주지 않는다. 게다가 그 배너는
             *  스크롤을 내려야 보이는 자리에 있다.
             *
             *  기사유형 한 줄이 통한 자리에 같은 방식으로 한 줄 더 둔다.
             *  팝업은 한 번이고 헤더는 매일이다. 조르지 않고, 누르면 그 자리에서 켤 수 있게 한다.
             *  노출 게이트는 아래 자동기록 카드와 같다(play=전체, onestore=권한 보유자). */
            run {
                val autoAllowed = if (com.callradar.app.BuildConfig.FLAVOR == "play") true
                                  else (acctAdmin || acctEntitled)
                val tick = com.callradar.app.MainActivity.permCheckTick.value
                val accNow = remember(refreshKey, tick) {
                    (android.provider.Settings.Secure.getString(
                        context.contentResolver, "enabled_accessibility_services") ?: "")
                        .contains("com.callradar.app/com.callradar.app.NaviIntentReceiver")
                }
                var askAuto by remember { mutableStateOf(false) }
                if (autoAllowed && !accNow) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .background(Color(0xFF3A2A12), RoundedCornerShape(10.dp))
                            .clickable { askAuto = true }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("\uD83E\uDD16", fontSize = 14.sp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (noFareCount > 0) "요금 안 들어온 운행 ${noFareCount}건 \u2014 자동기록이 꺼져 있습니다"
                            else "자동기록이 꺼져 있습니다 \u2014 요금을 손으로 넣어야 합니다",
                            fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        Text("\u203A", fontSize = 18.sp, color = accent)
                    }
                }
                if (askAuto) com.callradar.app.screen.AutoRecordSetupDialog(context) { askAuto = false }
            }
            // 월 누적 + 지출 + 순수익
            val cal = Calendar.getInstance(); val month = cal.get(Calendar.MONTH) + 1
            val monthFare = profile?.monthFare ?: 0
            val monthCash = profile?.monthCash ?: 0
            val monthTip = profile?.monthTip ?: 0
            val monthCard = (profile?.monthCard ?: 0).let { if (it > 0) it else monthFare - monthCash }  // 구버전 서버 대비 폴백
            val cashToCompany = prefs.getBoolean("cash_to_company", false)
            val annualLeave = prefs.getInt("annual_leave", 0)
            val workDays = workDaysSetting  // 설정한 만근일 (25/26 등), 오늘날짜 아님
            val isCorporate = driverType == "corporate"
            // 사납금 = 일사납금 × (만근일 − 연차)
            val sanapDays = (workDays - annualLeave).coerceAtLeast(0)
            // [v19] 실제 매출 있는 날 수만큼만 사납금·가스 차감 (월초/데이터 적을 때 과다 마이너스 방지). 만근일 상한.
            val billDays = if (monthWorkedDays > 0) monthWorkedDays.coerceAtMost(sanapDays) else 0
            val sanapTotal = dailySanap * billDays
            val lpgMonthly = lpgDailyCost * billDays
            // 회사 정산 기준 매출: 현금 납부하면 전체, 아니면 카드/플랫폼만
            val companyRevenue = if (cashToCompany) monthFare else monthCard
            val netIncome = (if (isCorporate) companyRevenue - sanapTotal else monthFare) - lpgMonthly - businessExpense
            // [v19] 급여명세서 기반 월 고정 공제 (기본급 +, 4대보험/조합비/기타공제 −) — 법인만
            // payZeroNet: 실급여 0(기본급 명목상·도급/전차금제) → 명세서는 홈 실수령에 0 기여, 도급 초과수익만 반영
            val payZeroNet = prefs.getBoolean("pay_zero_net", false)
            /* ★★ [2026-12-02] **기본급이 명목인 것과 공제가 실제인 것은 별개다.**
             *
             *  여태 payZeroNet 하나로 기본급·공제를 통째로 껐다. 도급 기사는 기본급이
             *  명목(4대보험 산정용)이라 끄는 게 맞지만, **공제는 실제로 빠진다.**
             *
             *  대표 2026년 10월 명세서(다연상운)가 그걸 보여준다:
             *    발생금액 6,177,548 − 공제계 868,307 + 부가세 747,607 = 차인지급액 6,056,847
             *  공제계 868,307 은 명목이 아니라 실제로 통장에서 빠진 돈이다.
             *  이걸 0 으로 두면 실수령이 그만큼 **많게** 나온다 — 틀린 방향으로 틀린다.
             *
             *  그래서 스위치를 나눈다: 기본급만 명목 처리하고, 공제는 법인이면 그대로 뺀다. */
            val payBase = if (isCorporate && !payZeroNet) prefs.getInt("pay_base", 0) else 0
            val payIns = if (isCorporate) prefs.getInt("pay_insurance", 0) else 0
            val payUnion = if (isCorporate) prefs.getInt("pay_union", 0) else 0
            val payOther = if (isCorporate) prefs.getInt("pay_other_deduct", 0) else 0
            val payNominalBase = if (isCorporate && payZeroNet) prefs.getInt("pay_base", 0) else 0  // 명목 기본급(표시용)
            // 기사 실수령: 현금 미납부면 발생액 + 현금(내 몫) + 기본급 − 4대보험 − 조합비 − 기타공제 (실급여0이면 명세서 0 기여)
            val takeHome = (if (isCorporate && !cashToCompany) netIncome + monthCash else netIncome) + monthTip - personalExpense - miscExpense + payBase - payIns - payUnion - payOther
            // [v21 재설계] 홈에서 계산된 실수령·월매출을 캐시 → 기록 '월급' 탭이 동일값 표시 (계산 로직 무손상)
            LaunchedEffect(takeHome, netIncome, monthFare, month) {
                prefs.edit()
                    .putInt("cached_takehome", takeHome)
                    .putInt("cached_net_income", netIncome)
                    .putInt("cached_month_fare", monthFare)
                    .putInt("cached_takehome_month", month)
                    .putBoolean("cached_is_corporate", isCorporate)
                    .apply()
            }
            // [v21 재설계] 오늘 매출 — 홈 최상단(오늘 중심)
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
                if (!homeLoaded) {
                    Box(modifier = Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = accent, strokeWidth = 3.dp, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.height(10.dp))
                            Text("오늘 매출 불러오는 중…", fontSize = 12.sp, color = muted)
                        }
                    }
                } else
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            /* [2026-11-18] 주인공 숫자를 **내 몫**으로 올린다.
                             *  도급 기사에게 그날의 답은 매출이 아니라 사납금 떼고 남는 돈이다.
                             *  여태 큰 글씨는 매출이었고 순수익은 그 밑 11sp 한 줄이었다 —
                             *  정작 궁금한 숫자가 제일 작았다.
                             *  단, 사납금·가스비가 설정되지 않은 기사에게는 순수익이 매출과 같아
                             *  올려봐야 같은 숫자가 두 번 보일 뿐이다. 그때는 지금처럼 매출을 크게 둔다. */
                            val effDailySanap = if (isCorporate) dailySanap else 0
                            val hasNetBasis = effDailySanap > 0 || lpgDailyCost > 0
                            if (hasNetBasis) {
                                val sanapDaysQuota = (workDaysSetting - prefs.getInt("annual_leave", 0)).coerceAtLeast(0)
                                val owedSanap = effDailySanap * sanapDaysQuota
                                val sanapMet = isCorporate && effDailySanap > 0 && sanapDaysQuota > 0 && owedSanap > 0 &&
                                    (monthWorkedDays > sanapDaysQuota || (profile?.monthFare ?: 0) >= owedSanap)
                                /* ★★ [2026-11-25 대표 제보] "앱 키니까 −14,994 찍혀 있다."
                                 *
                                 *  자정이 막 지나 매출이 0원인데 고정비(유류비·사납금)를 그대로 깔아서
                                 *  '오늘 내 몫'이 **마이너스**로 떴다. 하루를 시작하며 보는 첫 숫자가 그것이다.
                                 *
                                 *  틀린 계산이기도 하다 — 사납금도 유류비도 **일을 해야 생기는 돈**이다.
                                 *  운행이 0건이면 아직 시작도 안 한 날이거나 쉬는 날이고, 그날 고정비는 0이다.
                                 *  (월 누적은 이미 '매출 있는 날 수'만큼만 깐다. 여기만 매일 깔고 있었다.)
                                 *
                                 *  운행이 하나라도 있으면 음수도 그대로 보여준다. 그건 사실이고,
                                 *  오늘 아직 사납금을 못 채웠다는 뜻이라 기사가 알아야 하는 숫자다. */
                                val startedToday = todayTrips > 0 || todayFare > 0
                                val todayNet = if (startedToday)
                                    calcNetIncome(todayFare, 1, if (sanapMet) 0 else effDailySanap) else 0
                                Text("오늘 내 몫", fontSize = 12.sp, color = muted)
                                Text(if (startedToday) "${String.format("%,d", todayNet)}원" else "아직 시작 전",
                                    fontSize = if (startedToday) 32.sp else 24.sp, fontWeight = FontWeight.Bold,
                                    color = if (todayNet > 0) green else muted)
                                // 매출은 근거로 한 줄 — 색은 '들어온 돈' 파랑으로 통일(달력·기록과 같은 규칙).
                                Text((if (sanapMet) "사납금 완납 · " else "") + "매출 ${String.format("%,d", todayFare)}원",
                                    fontSize = 11.sp, color = Color(0xFF60A5FA), modifier = Modifier.padding(top = 2.dp))
                                /* [2026-11-25] 뺀 돈을 **보이게** 한다.
                                 *  대표 제보: "유류비를 고정해놓은 게 없는데 그 항목 칸도 안 보여."
                                 *  −14,994 가 어디서 왔는지 알 길이 없으면 숫자를 못 믿는다.
                                 *  실측인지 직접 정한 값인지도 같이 적는다. */
                                run {
                                    val parts = buildList {
                                        if (!sanapMet && effDailySanap > 0) add("사납금 ${String.format("%,d", effDailySanap)}")
                                        if (lpgDailyCost > 0) add("유류 ${String.format("%,d", lpgDailyCost)}" +
                                            (if (fuelManualSet >= 0) "(직접)" else "(실측)"))
                                    }
                                    if (parts.isNotEmpty() && startedToday)
                                        Text("− " + parts.joinToString(" · ") + "원", fontSize = 10.sp, color = muted,
                                            modifier = Modifier.padding(top = 1.dp))
                                }
                            } else {
                                Text("오늘 매출", fontSize = 12.sp, color = muted)
                                Text(if (todayFare > 0) "${String.format("%,d", todayFare)}원" else "0원",
                                    fontSize = 32.sp, fontWeight = FontWeight.Bold, color = if (todayFare > 0) green else muted)
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            val progress = (todayFare.toFloat() / goalFare.toFloat()).coerceIn(0f, 1f)
                            Text("${(progress * 100).toInt()}%", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = if (progress >= 1f) green else accent)
                            TextButton(onClick = { goalInput = goalFare.toString(); sanapInput = dailySanap.toString(); showGoalDialog = true }, contentPadding = PaddingValues(0.dp)) { Text("목표 ${String.format("%,d", goalFare)}원 ✏️", fontSize = 11.sp, color = muted) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val progress = (todayFare.toFloat() / goalFare.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(6.dp), color = if (progress >= 1f) green else accent, trackColor = AppTheme.surface2)
                    Spacer(Modifier.height(14.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("$todayTrips", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = AppTheme.text); Text("오늘 콜", fontSize = 11.sp, color = muted) }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { val avg = if (todayTrips > 0) todayFare / todayTrips else 0; Text("${String.format("%,d", avg)}", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = AppTheme.text); Text("콜 평균", fontSize = 11.sp, color = muted) }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text(if (todayFare >= goalFare) "달성!" else "${String.format("%,d", goalFare - todayFare)}", fontSize = if (todayFare >= goalFare) 18.sp else 20.sp, fontWeight = FontWeight.Bold, color = if (todayFare >= goalFare) green else AppTheme.text); Text(if (todayFare >= goalFare) "목표완료" else "남은금액", fontSize = 11.sp, color = muted) }
                    }
                    /* ★★ [2026-11-25 대표 지적] "전표를 앱에 찍는 게 메인 화면에 있어야 되는데 안 보여."
                     *
                     *  맞는 말이었다. 여태 더보기 메뉴 한참 아래에 묻혀 있었다.
                     *  전표 한 장이면 화면에 안 뜨는 통행료·호출료가 한꺼번에 맞고,
                     *  자동기록이 통째로 놓친 운행까지 되살아난다(orphan 복구).
                     *  **앱에서 가장 강한 도구인데 가장 안 보이는 자리에 있었다.**
                     *
                     *  자리는 여기가 맞다 — 이 카드가 '오늘 매출'을 말하는 곳이고,
                     *  전표는 그 숫자가 맞는지 확인하는 유일한 원천이다. 숫자 바로 밑에 둔다.
                     *  (별도 카드로 만들지 않는다. 홈에 카드가 하나 더 늘면 그만큼 아래가 밀린다.) */
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = AppTheme.surface2)
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { try { com.callradar.app.MeterReceiptActivity.start(context) } catch (e: Exception) {} }
                            .padding(top = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("🧾", fontSize = 16.sp)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text("전표로 오늘 매출 맞추기", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                            Text("미터기 '당일상세거래내역' 한 장이면 통행료·호출료까지 들어갑니다",
                                fontSize = 10.sp, color = muted, lineHeight = 13.sp)
                        }
                        Text("›", fontSize = 20.sp, color = accent)
                    }
                }
            }

            /* ★★ [2026-11-30] 귀로 — 매출 카드 바로 아래. 거점 밖일 때만 펼쳐진다.
             *  여태 귀로의 유일한 출구가 결제 직후 5초 오버레이였다. 운전 중에 뜨고 사라지며
             *  놓치면 다시 볼 길이 없었다. 기사가 "그럼 어디로 가지"를 제일 오래 고민하는 건
             *  손님 내려주고 차 세워놓고 있는 동안이고, 그때 보는 화면이 홈이다.
             *  검증(11/30): 서버는 제대로 답하고 있었다 — 공항 서울행 50%·1순위 운서동 75%.
             *  기능이 아니라 출구가 없었던 문제다. */
            if (userId.isNotBlank()) {
                HomewardCard(userId = userId, modifier = Modifier.padding(bottom = 12.dp))
            }

            /* ★ [2026-11-30] 접근성이 풀렸을 때의 경고를 홈 상단으로 올린다.
             *  경고가 없던 건 아니다 — '자동 기록' 행 안에 빨간 문구가 있었다. 하지만 그 자리는
             *  "켜러 들어간 사람"이 보는 자리고, 이 배너는 "안 켜진 줄 모르는 사람"이 보는 자리다.
             *  재설치·업데이트 때 안드로이드가 접근성 바인딩을 끊는다(정상 동작이고 스토어
             *  자동 업데이트에서도 간혹 일어난다). 기사 눈에는 "어제까지 되던 게 오늘 안 된다"로만
             *  보인다. 꺼졌을 때만 나타나므로 평소에는 자리를 차지하지 않는다. */
            AccBrokenBanner(modifier = Modifier.padding(bottom = 12.dp))

            // [v18] 근무 세션 (핸들링 스타일: 시간 카운팅 + 일시정지/재개 + 시간당 매출) — 순수 prefs, 앱 죽어도 이어짐
            run {
                val sessionEnabled = prefs.getBoolean("work_session_enabled", true)
                var workStart by remember { mutableStateOf(prefs.getLong("work_start", 0L)) }
                var pausedTotal by remember { mutableStateOf(prefs.getLong("work_paused_total", 0L)) }
                var pauseStart by remember { mutableStateOf(prefs.getLong("work_pause_start", 0L)) }
                var nowTick by remember { mutableStateOf(System.currentTimeMillis()) }
                var workDist by remember { mutableStateOf(prefs.getFloat("work_distance_m", 0f)) }
                // [v59] 로컬 출근/일시정지/재개/퇴근 직후 시각 — 20초 투폰 pull이 아직 서버에 반영 안 된 옛 상태로 로컬 일시정지를 덮어써 재개시키던 버그 방지.
                var lastLocalWorkChange by remember { mutableStateOf(0L) }
                val distEnabled = prefs.getBoolean("work_dist_enabled", true)
                var maxHours by remember { mutableStateOf(prefs.getInt("work_max_hours", 0)) }  // [v23] 근무 최대시간 자동마감(0=끔)
                val active = workStart > 0L
                val paused = pauseStart > 0L
                // [v41] 영업일(day_start_hour 기준) 키 — 하루 안 여러 출퇴근을 하나로 누적하기 위한 기준.
                // ★ [2026-09-10] 영업일 판정은 BusinessDay 한 곳에서만 한다.
                //   예전엔 이 함수가 **컴포저블 안의 지역 함수**라 다른 파일이 못 썼고,
                //   그래서 WorkSegments·SimpleHomeScreen 이 각자 다시 구현했다.
                //   공식이 셋이 되자 근무시간이 서로 어긋났다(유저 103 제보).
                fun workDayKey(): Long = com.callradar.app.BusinessDay.key(context)
                // [v2] 투폰 근무세션 동기화 — 로컬 변경을 서버로 push (출근/일시정지/재개/퇴근 때 호출)
                fun pushWorkSession(ws: Long, pt: Long, ps: Long, sf: Int) {
                    lastLocalWorkChange = System.currentTimeMillis()   // [v59] 로컬 변경 표시 → 30초간 pull이 서버로 덮지 않음
                    if (userId.isEmpty()) return
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val json = JSONObject().apply { put("user_id", userId); put("work_start", ws); put("paused_total", pt); put("pause_start", ps); put("start_fare", sf) }
                                val conn = (URL("$SERVER_URL/api/work-session").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }; conn.responseCode
                            }
                        } catch (e: Exception) {}
                    }
                }
                // [v17][#5] 퇴근 요약 카드
                var showEndSummary by remember { mutableStateOf(false) }
                var showDistReset by remember { mutableStateOf(false) }   // [거리초기화] 오염된 세션거리(548km 등) 수동 리셋
                var showPastSessions by remember { mutableStateOf(false) }   // [v41] 지난 근무 기록 보기/공유
                var showEndConfirm by remember { mutableStateOf(false) }   // [v23] 실수 퇴근 방지 확인
                /* ★★ [2026-11-24] 호출료 입력 대기 — 우버가 요금 화면에 안 띄우는 돈.
                 *  실측(대표 전표 대조 11/22~23): 하루 33,000원, 매출의 약 6%.
                 *  접근성이 배차 배지로 "붙는다"는 사실만 찍어두고, 금액은 여기서 묻는다.
                 *  퇴근 때 묻는 이유 — 우버는 이어타기가 되므로 운행 직후엔 다음 손님이 이미 타 있다.
                 *  (상세: screen/CallFeeDialog.kt 머리말) */
                var callFeeItems by remember { mutableStateOf<List<com.callradar.app.screen.CallFeeItem>>(emptyList()) }
                var callFeeCommon by remember { mutableStateOf<List<Int>>(emptyList()) }
                var tollFeeItems by remember { mutableStateOf<List<com.callradar.app.screen.CallFeeItem>>(emptyList()) }
                var tollFeeCommon by remember { mutableStateOf<List<Int>>(emptyList()) }
                var showCallFee by remember { mutableStateOf(false) }
                var sumGrossMin by remember { mutableStateOf(0L) }
                var sumNetMin by remember { mutableStateOf(0L) }
                var sumDistKm by remember { mutableStateOf(0f) }
                var sumFare by remember { mutableStateOf(0) }
                var sumPerHour by remember { mutableStateOf(0) }
                var sumFixedCost by remember { mutableStateOf(0) }   // [v24 진화②] 일 유류비+사납금
                var sumNetProfit by remember { mutableStateOf(0) }   // [v24 진화②] 교대 예상 순수익
                // [통행료] 기사가 하이패스로 먼저 내고 요금에 합산해 받은 뒤 급여로 정산받는 대납금.
                //  매출에 섞여 있어 빼줘야 실적이 맞고, 월 누적은 급여명세서와 대조하는 기준이 된다.
                var sumToll by remember { mutableStateOf(0) }        // 오늘 선결제한 통행료
                var monthToll by remember { mutableStateOf(0) }      // 이번 달 누적(급여 대조용)
                fun startMeter() { try { ContextCompat.startForegroundService(context, Intent(context, WorkSessionService::class.java)) } catch (e: Exception) {} }
                fun stopMeter() { try { context.stopService(Intent(context, WorkSessionService::class.java)) } catch (e: Exception) {} }
                // [v93] 퇴근 = 위치 수집 종료. 신고서에 "근무 상태인 동안에 한함"으로 신고했으므로 실제로도 그래야 한다.
                //  자동기록은 계속 켜져 있어도 된다 — 콜이 잡히면 자동출근이 일어나 그때 다시 뜬다.
                fun stopLocationTracking() { try { context.stopService(Intent(context, com.callradar.app.LocationTrackingService::class.java)) } catch (e: Exception) {} }
                // [v23] 퇴근 실행(확인 후 호출). 이어가기용으로 직전 세션 스냅샷도 저장.
                // [원스토어 반려수정] 어떤 예외가 나도 '퇴근'으로 앱이 죽지 않도록 전체를 안전망으로 감쌈.
                val endShiftNow = {
                  try {
                    val now = System.currentTimeMillis()
                    com.callradar.app.WorkResume.clear(context)          // [v93] 퇴근 → 자동 재개 안내 정리
                    stopLocationTracking()                               // [v93] 퇴근 → 위치 수집 중단
                    com.callradar.app.WorkSegments.close(context, now)   // [근무 구간] 퇴근 → 마지막 구간 닫기
                    // [유저요청] 퇴근하면 화면 위 플로팅 버튼도 같이 내린다(설정은 유지 → 앱 다시 열면 복귀)
                    try { (context as? com.callradar.app.MainActivity)?.hideFloatingForShiftEnd() } catch (e: Exception) {}
                    val netMs = ((now - workStart) - pausedTotal - (if (paused) now - pauseStart else 0L)).coerceAtLeast(0L)
                    val grossMs = (now - workStart).coerceAtLeast(0L)
                    // [v41] 하루(영업일) 누적 — 오전·오후 여러 출퇴근을 하나로 합쳐 영수증을 '하루 총합'으로.
                    //  이번 세션분을 당일 누적(work_day_net_ms/gross_ms)에 더하고, 매출·거리는 당일 첫 출근 기준으로 계산.
                    val dayKey = workDayKey()
                    val sameDay = prefs.getLong("work_day_key", 0L) == dayKey
                    // [버그수정] 16시간 초과 세션 = 퇴근 깜빡한 유령 → 하루 누적에 더하지 않음(25시간 오염 방지)
                    val realSession = grossMs < 16L * 3600000L
                    val dayNetMs = (if (sameDay) prefs.getLong("work_day_net_ms", 0L) else 0L) + (if (realSession) netMs else 0L)
                    val dayGrossMs = (if (sameDay) prefs.getLong("work_day_gross_ms", 0L) else 0L) + (if (realSession) grossMs else 0L)
                    val dayStartFare = if (sameDay) prefs.getInt("work_day_start_fare", prefs.getInt("work_start_fare", 0)) else prefs.getInt("work_start_fare", 0)
                    prefs.edit().putLong("work_day_key", dayKey).putLong("work_day_net_ms", dayNetMs).putLong("work_day_gross_ms", dayGrossMs).putInt("work_day_start_fare", dayStartFare).apply()
                    val sFare = todayFare.coerceAtLeast(0)   // [시간당매출 정정] 영수증도 오늘 총매출 기준으로 통일(라이브 카드와 일치)
                    val hrs = dayNetMs / 3600000.0
                    sumGrossMin = dayGrossMs / 60000L
                    sumNetMin = dayNetMs / 60000L
                    // [km폭주 수정②] 비현실(>16h 유령) 세션은 거리 신뢰불가 → 0. (workStart 스톨로 미터가 오래 돌아 수백 km 누적되던 것 차단)
                    sumDistKm = if (realSession) prefs.getFloat("work_distance_m", 0f) / 1000f else 0f
                    sumFare = sFare
                    // [2026-08-28] 이 값은 카톡 공유·로컬 이력·서버 work-session/close 세 곳으로 나간다.
                    //  가드가 3분이라 "3분 근무 + 하루매출 30만원 = 시간당 598만원"이 DB에 박제될 수 있었다.
                    val hrsRate = maxOf(hrs, todayActiveHours.toDouble())
                    sumPerHour = if (hrsRate >= 1.0) (sFare / hrsRate).toInt() else 0
                    // [v24 진화②] 교대별 손익 — 일 유류비+사납금 빼고 예상 순수익 (하루 1회만 차감)
                    // [개인/법인 분리] 개인택시는 사납금이 없음 → 고정비=유류만. 법인만 사납 포함(잔존 사납값 누출 방지).
                    val effShiftSanap = if (driverType == "corporate") prefs.getInt("daily_sanap", 0) else 0
                    // [2026-08-29] 실측 하루 연료비 우선 — 위 lpgDailyCost 와 같은 규칙이어야 한다
                    //  (정관: 같은 지표의 가드가 자리마다 다르면 이미 사고가 난 것).
                    // [2026-11-25] 위 lpgDailyCost 와 같은 우선순위를 쓴다 — 자리마다 다르면 이미 사고다.
                    sumFixedCost = lpgDailyCost + effShiftSanap
                    sumNetProfit = (sFare - sumFixedCost).coerceAtLeast(0)
                    // [통행료] 오늘·이번 달 선결제액을 영수증에 실어준다. 실패해도 영수증은 그대로 뜬다.
                    if (userId.isNotEmpty()) scope.launch {
                        try {
                            val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA)
                                .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date())
                            val txt = withContext(Dispatchers.IO) {
                                (URL("$SERVER_URL/api/tolls/summary/$userId?date=$today").openConnection().apply {
                                    com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") }
                                    connectTimeout = 6000; readTimeout = 10000
                                } as HttpURLConnection).inputStream.bufferedReader().readText()
                            }
                            val o = JSONObject(txt)
                            sumToll = o.optInt("total", 0)
                            monthToll = o.optJSONObject("month")?.optInt("total", 0) ?: 0
                        } catch (e: Exception) {}
                    }
                    com.callradar.app.TimingLog.send(context, "shift_end", amount = sFare)
                    try {
                        val log = try { JSONArray(prefs.getString("work_session_log", "[]")) } catch (e: Exception) { JSONArray() }
                        // [중복영수증 수정] 영수증은 '하루 누적 스냅샷' → 같은 날(KST) 재퇴근이면 이전 항목 대체.
                        //  (퇴근 후 자동대기 배지 탭 → 자동 재출근 → 재퇴근 시 같은 값이 두 줄 쌓이던 문제)
                        val dayOf = { ms: Long -> (ms + 9L * 3600_000L) / 86_400_000L }
                        val kept = JSONArray()
                        for (i in 0 until log.length()) {
                            val e0 = log.optJSONObject(i) ?: continue
                            if (dayOf(e0.optLong("end", 0L)) != dayOf(now)) kept.put(e0)
                        }
                        kept.put(JSONObject().apply { put("end", now); put("grossMin", sumGrossMin); put("netMin", sumNetMin); put("distKm", sumDistKm.toDouble()); put("fare", sFare); put("perHour", sumPerHour) })
                        val trimmed = if (kept.length() > 90) JSONArray().also { for (i in kept.length() - 90 until kept.length()) it.put(kept.get(i)) } else kept
                        prefs.edit().putString("work_session_log", trimmed.toString()).apply()
                    } catch (e: Exception) {}
                    // [v56] 근무세션 요약(시간·km·매출) 서버 저장 — 퇴근 시 1회. 진단·크로스디바이스용, 좌표 아닌 집계값이라 부담 거의 없음.
                    run {
                        val sStart = workStart; val sEnd = now
                        val gMin = sumGrossMin; val nMin = sumNetMin; val dKm = sumDistKm; val sF = sFare; val pH = sumPerHour
                        /* [2026-09-03 유저 108] 여기 값이 **DB에 박제**된다. 정지 시간이 분모에 남으면 영구히 틀린다.
                         *  근무 구간을 지금(초기화 전에) 문자열로 떠 둔다. 아래에서 구간 기준으로 다시 계산한다. */
                        val segQ = try { com.callradar.app.WorkSegments.segments(context).joinToString(",") { (a, b) -> "$a-$b" } } catch (e: Exception) { "" }
                        if (userId.isNotEmpty()) scope.launch {
                            try { withContext(Dispatchers.IO) {
                                /* [v94 매출 0원 수정] 세션 매출은 '오늘 매출'이 아니라 '세션 기간 매출'로 구한다.
                                 * 2026-08-26 기사 제보: 영업일 시작 09시에 09:03 퇴근 → 305,400원이 0원으로 저장.
                                 * sFare 는 todayFare(=/api/today) 라 그 순간 이미 새 영업일을 보고 있었다.
                                 * 여기는 백그라운드라 한 번 더 물어도 퇴근이 느려지지 않는다. 실패하면 기존 값 유지. */
                                var fF = sF; var fP = pH
                                /* ★★ [2026-09-10] 분자를 바꾸면 **분모도 같이 보내야 한다.**
                                 *  예전엔 fare·per_hour 만 근무구간 값으로 바꾸고 net_min 은 prefs 값을 그대로 보냈다.
                                 *  그래서 서버에 `per_hour × net_min/60 ≠ fare` 인 행이 계속 쌓였다
                                 *  (30일 실측 10건 · 여러 기사). 검산이 안 되는 기록은 나중에 아무것도 증명하지 못한다. */
                                var fN = nMin
                                try {
                                    if (sStart > 0 && sEnd > sStart) {
                                        val fc = (URL("$SERVER_URL/api/fare-range/$userId?from=$sStart&to=$sEnd").openConnection().apply {
                                            com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") }
                                        } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }
                                        val rf = JSONObject(fc.inputStream.bufferedReader().readText()).optInt("fare", -1)
                                        if (rf >= 0 && rf != sF) {
                                            fF = rf
                                            fP = if (nMin > 5) (rf / (nMin / 60.0)).toInt() else 0
                                        }
                                    }
                                    /* ★ 근무 구간이 있으면 그게 진실이다 — 분자·분모의 기간이 정확히 일치한다.
                                     *  `/api/fare-range` 는 출근~퇴근을 통째로 보므로 **정지 구간의 운행까지** 분자에 넣고,
                                     *  분모 nMin 은 정지를 뺀 값이라 둘의 기간이 어긋난다. 구간 기준이면 그 어긋남이 없다. */
                                    if (segQ.isNotBlank()) {
                                        val sc = (URL("$SERVER_URL/api/fare-segments/$userId?seg=$segQ").openConnection().apply {
                                            com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") }
                                        } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }
                                        val so = JSONObject(sc.inputStream.bufferedReader().readText())
                                        val sFareSeg = so.optInt("fare", -1); val wMs = so.optLong("workedMs", 0L)
                                        if (sFareSeg >= 0 && wMs > 0L) {
                                            fF = sFareSeg
                                            fP = if (wMs >= 3600000L) (sFareSeg / (wMs / 3600000.0)).toInt() else 0
                                            fN = wMs / 60000L      // ← 분자를 바꿨으니 분모도 같은 것으로
                                        }
                                    }
                                } catch (e: Exception) {}
                                val j = JSONObject().apply { put("user_id", userId); put("started_at", sStart); put("ended_at", sEnd); put("gross_min", gMin); put("net_min", fN); put("dist_km", dKm.toDouble()); put("fare", fF); put("per_hour", fP) }
                                val conn = (URL("$SERVER_URL/api/work-session/close").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                                conn.outputStream.use { it.write(j.toString().toByteArray(Charsets.UTF_8)) }; conn.responseCode
                            } } catch (e: Exception) {}
                        }
                    }
                    // 이어가기용 스냅샷 저장(잘못 퇴근 시 복구)
                    prefs.edit().putLong("last_work_start", workStart).putLong("last_work_paused_total", pausedTotal).putLong("last_work_end", now).apply()
                    workStart = 0L; pausedTotal = 0L; pauseStart = 0L
                    // [km폭주 수정①] 퇴근 시 세션 거리 0으로 초기화 — 다음 세션으로 누적 이월되던 것 차단(634→1228km 원인).
                    run { try { com.callradar.app.FloatingTripService.hide(context) } catch (e: Exception) {} }
                    prefs.edit().putLong("work_start", 0L).putLong("work_paused_total", 0L).putLong("work_pause_start", 0L).putFloat("work_distance_m", 0f).putBoolean("meter_local", false).apply()
                    workDist = 0f
                    pushWorkSession(0L, 0L, 0L, 0)
                    stopMeter()
                    com.callradar.app.TrackSync.uploadRecent(context)   // [v44] 퇴근 시 오늘 궤적 서버 백업
                    com.callradar.app.WorkAutoEnd.cancel(context)
                    com.callradar.app.ScreenCaptureService.stopSession(context)   // [v24] 퇴근 시 화면권한 해제
                    com.callradar.app.Telemetry.log(context, "shift_end", "home", meta = sumFare.toString())
                    showEndSummary = true
                    /* 영수증이 떠 있는 동안 비어 있는 호출료를 받아둔다 → 확인을 누르면 바로 뜬다.
                     *  실패하면 빈 목록이라 아무 일도 안 일어난다. 서버가 느려서 퇴근이 막히면 안 된다. */
                    scope.launch {
                        try {
                            val (its, com0) = com.callradar.app.screen.fetchCallFeePending(context)
                            callFeeItems = its; callFeeCommon = com0
                            val (tits, tcom) = com.callradar.app.screen.fetchTollPending(context)
                            tollFeeItems = tits; tollFeeCommon = tcom
                        } catch (e: Exception) {}
                    }
                  } catch (e: Exception) {
                    // 안전망: 예상치 못한 예외에도 세션은 종료 상태로 만들고 요약을 띄운다(강제종료 방지).
                    try {
                        workStart = 0L; pausedTotal = 0L; pauseStart = 0L
                        run { try { com.callradar.app.FloatingTripService.hide(context) } catch (e: Exception) {} }
                    prefs.edit().putLong("work_start", 0L).putLong("work_paused_total", 0L).putLong("work_pause_start", 0L).putFloat("work_distance_m", 0f).putBoolean("meter_local", false).apply()
                        workDist = 0f
                    } catch (e2: Exception) {}
                    try { stopMeter() } catch (e2: Exception) {}
                    showEndSummary = true
                  }
                }
                if (showCallFee) {
                    com.callradar.app.screen.CallFeeDialog(
                        items = callFeeItems, common = callFeeCommon,
                        tollItems = tollFeeItems, tollCommon = tollFeeCommon,
                        // [2026-11-24] 오늘 아직 안 물었으면 주유 칸도 같이 띄운다(하루 한 번).
                        askFuel = !com.callradar.app.screen.fuelAskedToday(context),
                        onDone = {
                            showCallFee = false
                            // 저장한 건은 서버에서 빠진다 → 다시 받아 남은 것만 들고 있는다(홈 한 줄에 쓰인다).
                            scope.launch {
                                try {
                                    val (its, com0) = com.callradar.app.screen.fetchCallFeePending(context)
                                    callFeeItems = its; callFeeCommon = com0
                                    val (tits, tcom) = com.callradar.app.screen.fetchTollPending(context)
                                    tollFeeItems = tits; tollFeeCommon = tcom
                                } catch (e: Exception) {}
                            }
                        })
                }
                /* 홈을 열 때 한 번 본다. 한 번 놓친 호출료를 영영 안 채우는 걸 막는다 —
                 *  지금 0원 기록이 한 달째 안 채워지고 있다. */
                LaunchedEffect(Unit) {
                    try {
                        val (its, com0) = com.callradar.app.screen.fetchCallFeePending(context)
                        callFeeItems = its; callFeeCommon = com0
                        val (tits, tcom) = com.callradar.app.screen.fetchTollPending(context)
                        tollFeeItems = tits; tollFeeCommon = tcom
                    } catch (e: Exception) {}
                }
                LaunchedEffect(Unit) { if (workStart > 0L) { com.callradar.app.WorkAutoEnd.schedule(context, workStart, prefs.getInt("work_max_hours", 0)); if (prefs.getBoolean("meter_local", false) && paused == false && distEnabled) startMeter() } }  // [v23 예약복원 + km폭주③ 소유폰만 미터 재개]
                LaunchedEffect(active, paused) {
                    while (active && !paused) { nowTick = System.currentTimeMillis(); workDist = prefs.getFloat("work_distance_m", 0f); kotlinx.coroutines.delay(1000) }
                }
                // [v93 자동출근 미반영 수정] prefs 감시 — 백그라운드가 바꾼 근무상태를 화면이 바로 따라간다.
                //
                // 자동출근(NaviIntentReceiver.ensureWorkStarted)·자동재개(WorkResume)는 접근성/플로팅
                // 서비스에서 prefs를 직접 쓴다. 그런데 Compose의 workStart는 최초 조립 때 읽은 메모리
                // 값이라 prefs가 바뀌어도 화면은 '미출근' 그대로였다. 유일한 갱신 경로가 20초 서버 pull
                // 이었고 그건 왕복이 성공해야만 도니, 실패하면 화면은 영영 0 → "자동출근이 안 된다"로 보였다.
                //  · 바로 위 타이머는 while(active && !paused)라 미출근이면 안 돈다 → 여기서 따로 본다.
                //  · lastLocalWorkChange를 찍어, 20초 pull이 서버의 낡은 0으로 방금 켜진 출근을 되돌리지 못하게 막는다.
                LaunchedEffect(Unit) {
                    while (true) {
                        val pws = prefs.getLong("work_start", 0L)
                        val ppt = prefs.getLong("work_paused_total", 0L)
                        val pps = prefs.getLong("work_pause_start", 0L)
                        if (pws != workStart || ppt != pausedTotal || pps != pauseStart) {
                            workStart = pws; pausedTotal = ppt; pauseStart = pps
                            nowTick = System.currentTimeMillis()
                            lastLocalWorkChange = System.currentTimeMillis()
                            workDist = prefs.getFloat("work_distance_m", 0f)
                        }
                        kotlinx.coroutines.delay(3000)
                    }
                }
                // [v2] 투폰 근무세션 pull — 20초마다 서버 세션을 확인해 다른 폰의 출근/일시정지/퇴근을 반영
                LaunchedEffect(Unit) {
                    if (userId.isEmpty()) return@LaunchedEffect
                    while (true) {
                        try {
                            val o = withContext(Dispatchers.IO) { JSONObject((URL("$SERVER_URL/api/work-session/$userId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }.inputStream.bufferedReader().readText()) }
                            val rws = o.optLong("work_start", workStart); val rpt = o.optLong("paused_total", pausedTotal); val rps = o.optLong("pause_start", pauseStart)
                            // [v91] 이미 퇴근시킨 세션이 서버에서 되살아나는 것을 막는다.
                            //  lastLocalWorkChange는 앱 재시작 시 0이 되어 30초 방어가 무력해진다.
                            //  내 퇴근 시각보다 먼저 시작된 출근은 이미 끝낸 세션이므로 무시하고, 서버를 바로잡는다.
                            val endedAt = prefs.getLong("last_work_end", 0L)
                            val resurrect = rws > 0L && endedAt > 0L && rws < endedAt
                            if (resurrect) {
                                pushWorkSession(0L, 0L, 0L, 0)
                            } else if (rws > 0L && rws == workStart && rps == pauseStart && rpt < pausedTotal) {
                                /* ★ [2026-12-03 유저 1412 "확인 필요"] 같은 근무 세션에서 휴식 합계는 줄지 않는다.
                                 *  서버가 더 작다 = 내 휴식이 서버에 못 올라간 것(푸시 실패·푸시 누락).
                                 *  예전엔 여기서 서버 값으로 덮어 휴식이 사라졌고, 근무 구간(WorkSegments)은 잘린 채 남아
                                 *  표시 235분 vs 구간 198분 → METRIC_MISMATCH → 시간당 숫자가 숨겨졌다.
                                 *  덮지 않고 내 값을 다시 올린다. */
                                pushWorkSession(workStart, pausedTotal, pauseStart, prefs.getInt("work_start_fare", 0))
                            } else if ((rws != workStart || rpt != pausedTotal || rps != pauseStart) && System.currentTimeMillis() - lastLocalWorkChange > 30000L) {
                                workStart = rws; pausedTotal = rpt; pauseStart = rps; nowTick = System.currentTimeMillis()
                                prefs.edit().putLong("work_start", rws).putLong("work_paused_total", rpt).putLong("work_pause_start", rps).apply()
                                // [km폭주 수정③] pull은 미터 자동시작 안 함(유휴 보조폰 유령거리 차단). 로컬 출근한 폰만 미터.
                                //  원격 퇴근(rws==0) 시 미터 중지 + 이 폰의 거리 리셋(다른 폰에서 퇴근해도 유령거리 안 남게).
                                /* [서브폰 궤적 2026-11-18] 원격 출근이 넘어오면 **서비스를 켠다.**
                                 *  예전엔 "pull 은 미터 자동시작 안 함"이라 서브폰에 궤적이 아예 안 쌓였다.
                                 *  이제 거리는 meter_local 로 막고(WorkSessionService) 궤적만 기록하므로
                                 *  켜도 이중 누적이 나지 않는다. 미터 주인은 출근을 누른 폰 그대로다. */
                                if (rws > 0L && pauseStart == 0L) startMeter()
                                if (rws == 0L) { stopMeter(); prefs.edit().putBoolean("meter_local", false).putFloat("work_distance_m", 0f).putLong("last_work_end", System.currentTimeMillis()).apply(); workDist = 0f
                                    try { com.callradar.app.WorkSegments.close(context, System.currentTimeMillis()) } catch (e: Exception) {}
                                    com.callradar.app.FloatingTripService.hideIfIdle(context, "다른 폰 퇴근")   // [2026-12-03] 다른 폰 퇴근도 구간을 닫는다
                                }
                                if (rws > 0L) com.callradar.app.WorkAutoEnd.schedule(context, rws, maxHours) else com.callradar.app.WorkAutoEnd.cancel(context)
                            }
                        } catch (e: Exception) {}
                        kotlinx.coroutines.delay(20000)
                    }
                }
                // [v23] 퇴근 확인 — 실수로 눌러 세션이 초기화되는 것 방지
                if (showEndConfirm) {
                    val nowC = System.currentTimeMillis()
                    val netMsC = ((nowC - workStart) - pausedTotal - (if (paused) nowC - pauseStart else 0L)).coerceAtLeast(0L)
                    val hC = netMsC / 3600000L; val mC = (netMsC / 60000L) % 60
                    AlertDialog(
                        onDismissRequest = { showEndConfirm = false },
                        title = { Text("퇴근할까요?", color = AppTheme.text, fontWeight = FontWeight.Bold) },
                        text = { Text("지금까지 근무 ${hC}시간 ${mC}분. 퇴근하면 이 세션이 끝나고 시간·평균이 초기화돼요. 실수로 누른 거면 '계속 근무'를 누르세요.", fontSize = 13.sp, color = muted) },
                        confirmButton = { Button(onClick = { showEndConfirm = false; endShiftNow() }, colors = ButtonDefaults.buttonColors(containerColor = red)) { Text("🔴 퇴근", color = Color.White, fontWeight = FontWeight.Bold) } },
                        dismissButton = { OutlinedButton(onClick = { showEndConfirm = false }) { Text("계속 근무") } },
                        containerColor = AppTheme.card
                    )
                }
                // [거리초기화] 오염된 세션 거리(예: GPS 튐으로 548km)를 근무 중 수동 리셋. 확인 다이얼로그로 실수 방지.
                if (showDistReset) {
                    AlertDialog(
                        onDismissRequest = { showDistReset = false },
                        title = { Text("이동 거리 초기화?", color = AppTheme.text, fontWeight = FontWeight.Bold) },
                        text = { Text("이번 근무의 누적 이동 거리를 0km로 되돌려요. GPS 튐 등으로 거리가 비정상적으로 크게 잡혔을 때 사용하세요. (근무 시간·매출은 그대로예요.)", fontSize = 13.sp, color = muted) },
                        confirmButton = { Button(onClick = {
                            prefs.edit().putFloat("work_distance_m", 0f).apply(); workDist = 0f; showDistReset = false
                        }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("초기화", color = Color.Black, fontWeight = FontWeight.Bold) } },
                        dismissButton = { OutlinedButton(onClick = { showDistReset = false }) { Text("취소") } },
                        containerColor = AppTheme.card
                    )
                }
                // [v17][#5] 퇴근 요약 — [v2] 영수증 스타일 카드 + 공유
                if (showEndSummary) {
                    val gh = sumGrossMin / 60; val gm = sumGrossMin % 60
                    val nh = sumNetMin / 60; val nm = sumNetMin % 60
                    val mono = androidx.compose.ui.text.font.FontFamily.Monospace
                    val dateStr = java.text.SimpleDateFormat("yyyy-MM-dd (E)", java.util.Locale.KOREA).format(java.util.Date())
                    val dash = "─".repeat(22)
                    val receiptText = buildString {
                        append("📻 콜레이더 · 근무 영수증\n"); append("$dash\n")
                        append("날짜   $dateStr\n")
                        append("근무   ${gh}시간 ${gm}분 (순 ${nh}:${String.format("%02d", nm)})\n")
                        append("거리   ${String.format("%.1f", sumDistKm)} km\n")
                        append("매출   ${String.format("%,d", sumFare)}원\n")
                        append("시간당 ${String.format("%,d", sumPerHour)}원\n")
                        if (sumFixedCost > 0) { append("고정비(유류+사납) -${String.format("%,d", sumFixedCost)}원\n"); append("예상 순수익 ${String.format("%,d", sumNetProfit)}원\n") }
                        if (sumToll > 0) {
                            append("$dash\n")
                            append("통행료 선결제 ${String.format("%,d", sumToll)}원\n")
                            if (monthToll > 0) append("이번 달 누적 ${String.format("%,d", monthToll)}원\n")
                        }
                        append("$dash\n수고하셨습니다!")
                    }
                    AlertDialog(
                        onDismissRequest = { showEndSummary = false },
                        title = { Text("🧾 근무 영수증", color = AppTheme.text, fontWeight = FontWeight.Bold) },
                        text = {
                            Column(modifier = Modifier.fillMaxWidth().background(AppTheme.surface2, RoundedCornerShape(10.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Text("📻 콜레이더 · 근무 영수증", fontSize = 13.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                Text(dateStr, fontSize = 11.sp, fontFamily = mono, color = muted)
                                Text(dash, fontSize = 11.sp, fontFamily = mono, color = muted)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("총 근무", fontSize = 13.sp, fontFamily = mono, color = muted); Text("${gh}시간 ${gm}분", fontSize = 13.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = AppTheme.text) }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("순 근무", fontSize = 13.sp, fontFamily = mono, color = muted); Text("${nh}시간 ${nm}분", fontSize = 13.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = AppTheme.text) }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("이동 거리", fontSize = 13.sp, fontFamily = mono, color = muted); Text(String.format("%.1f km", sumDistKm), fontSize = 13.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = AppTheme.text) }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("운행 매출", fontSize = 13.sp, fontFamily = mono, color = muted); Text("${String.format("%,d", sumFare)}원", fontSize = 13.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = green) }
                                // [현금누락 안내] 현금은 자동 금액 소스가 없어 직접 안 넣으면 0원 → 매출 미반영. 미입력 건수를 영수증에 표시해 채우도록 유도.
                                if (noFareCount > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("⚠ 금액 미입력(현금 등)", fontSize = 12.sp, fontFamily = mono, color = accent); Text("${noFareCount}건 · 매출 미반영", fontSize = 12.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = accent) }
                                Text(dash, fontSize = 11.sp, fontFamily = mono, color = muted)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) { Text("시간당", fontSize = 13.sp, fontFamily = mono, color = muted); Text("${String.format("%,d", sumPerHour)}원", fontSize = 17.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = accent) }
                                if (sumFixedCost > 0) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("고정비(유류+사납)", fontSize = 12.sp, fontFamily = mono, color = muted); Text("-${String.format("%,d", sumFixedCost)}원", fontSize = 12.sp, fontFamily = mono, color = red) }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) { Text("예상 순수익", fontSize = 13.sp, fontFamily = mono, color = muted); Text("${String.format("%,d", sumNetProfit)}원", fontSize = 16.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = green) }
                                }
                                // [통행료] 내가 먼저 낸 돈 = 급여로 돌려받을 돈. 매출·순수익과 성격이 달라 따로 묶는다.
                                if (sumToll > 0) {
                                    Text(dash, fontSize = 11.sp, fontFamily = mono, color = muted)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("🛣 통행료 선결제", fontSize = 13.sp, fontFamily = mono, color = muted); Text("${String.format("%,d", sumToll)}원", fontSize = 13.sp, fontFamily = mono, fontWeight = FontWeight.Bold, color = Color(0xFF60A5FA)) }
                                    if (monthToll > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("  이번 달 누적", fontSize = 12.sp, fontFamily = mono, color = muted); Text("${String.format("%,d", monthToll)}원", fontSize = 12.sp, fontFamily = mono, color = Color(0xFF60A5FA)) }
                                    Text("  급여에 포함돼 돌아오는 금액입니다", fontSize = 10.sp, fontFamily = mono, color = muted)
                                }
                                Text("수고하셨습니다!", fontSize = 11.sp, fontFamily = mono, color = muted, modifier = Modifier.padding(top = 2.dp))
                            }
                        },
                        confirmButton = { Button(onClick = { showEndSummary = false; if (callFeeItems.isNotEmpty() || tollFeeItems.isNotEmpty() || !com.callradar.app.screen.fuelAskedToday(context)) showCallFee = true }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("확인", color = Color.Black) } },
                        dismissButton = { OutlinedButton(onClick = {
                            try { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, receiptText) }, "영수증 공유")) } catch (e: Exception) {}
                        }) { Text("📤 공유") } },
                        containerColor = card
                    )
                }
                // [v41] 지난 근무 기록 목록 + 각 건 공유 — 자정이 지나도 과거 근무 영수증을 다시 공유 가능.
                if (showPastSessions) {
                    val logArr = try { JSONArray(prefs.getString("work_session_log", "[]")) } catch (e: Exception) { JSONArray() }
                    val fmtP = java.text.SimpleDateFormat("M/d(E) HH:mm", java.util.Locale.KOREA).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }
                    AlertDialog(
                        onDismissRequest = { showPastSessions = false },
                        title = { Text("📋 지난 근무 기록", color = AppTheme.text, fontWeight = FontWeight.Bold) },
                        text = {
                            if (logArr.length() == 0) {
                                Text("아직 퇴근 기록이 없어요. 퇴근하면 여기에 쌓여요.", fontSize = 13.sp, color = muted)
                            } else {
                                Column(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (i in logArr.length() - 1 downTo 0) {
                                        val o = logArr.optJSONObject(i) ?: continue
                                        val endMs = o.optLong("end", 0L)
                                        val nmP = o.optLong("netMin", 0L); val nhP = nmP / 60; val nmmP = nmP % 60
                                        /* [0원 vs 미상] optInt(…,0) 으로 읽으면 '모른다' 가 다시 0원이 된다.
                                         *  자동마감 세션은 fareUnknown=true 로 적히므로(WorkAutoEndReceiver)
                                         *  그걸 먼저 보고, 금액 자리에는 숫자를 쓰지 않는다. */
                                        val fareUnknownP = o.optBoolean("fareUnknown", false) || !o.has("fare")
                                        val fareP = o.optInt("fare", 0)
                                        val phP = o.optInt("perHour", 0)
                                        val midTripP = o.optBoolean("closedMidTrip", false)
                                        val dkP = o.optDouble("distKm", 0.0)
                                        val dateP = if (endMs > 0) fmtP.format(java.util.Date(endMs)) else "-"
                                        Column(Modifier.fillMaxWidth().background(AppTheme.surface2, RoundedCornerShape(10.dp)).padding(12.dp)) {
                                            Text(dateP, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                            Text("근무 ${nhP}시간 ${nmmP}분 · ${String.format("%.1f", dkP)}km", fontSize = 12.sp, color = muted)
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                if (fareUnknownP) Column {
                                                    Text("매출 미상 · 자동 마감", fontSize = 12.sp, color = muted)
                                                    Text(
                                                        if (midTripP) "운행 중 마감돼 그 콜의 매출·거리가 빠졌어요"
                                                        else "퇴근을 안 눌러 세션 매출을 집계하지 못했어요",
                                                        fontSize = 11.sp, color = muted
                                                    )
                                                } else Text("매출 ${String.format("%,d", fareP)}원 · 시간당 ${String.format("%,d", phP)}원", fontSize = 12.sp, color = green)
                                                TextButton(onClick = {
                                                    val dashP = "─".repeat(22)
                                                    val txtP = buildString {
                                                        append("📻 콜레이더 · 근무 영수증\n"); append("$dashP\n")
                                                        append("날짜   $dateP\n")
                                                        append("근무   ${nhP}시간 ${nmmP}분\n")
                                                        append("거리   ${String.format("%.1f", dkP)} km\n")
                                                        // 영수증에도 0원을 쓰지 않는다 — 공유된 숫자가 남의 손에 가서 사실이 된다.
                                                        if (fareUnknownP) append("매출   미상 (자동 마감)\n")
                                                        else {
                                                            append("매출   ${String.format("%,d", fareP)}원\n")
                                                            append("시간당 ${String.format("%,d", phP)}원\n")
                                                        }
                                                        append("$dashP\n수고하셨습니다!")
                                                    }
                                                    try { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, txtP) }, "영수증 공유")) } catch (e: Exception) {}
                                                }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("📤 공유", fontSize = 12.sp, color = accent) }
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = { Button(onClick = { showPastSessions = false }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("닫기", color = Color.Black) } },
                        containerColor = card
                    )
                }
                if (sessionEnabled) {
                    // [v41] 라이브 카드도 '하루 누적'으로 — 당일 완료 세션분 + 현재 세션분을 이어서 표시.
                    val sameDayLive = prefs.getLong("work_day_key", 0L) == workDayKey()
                    // [버그수정] '퇴근 깜빡' 등으로 비현실적(>16h) 누적이 박히면 오염값 → 무시하고 자가치유(pref 정리).
                    //  (25시간처럼 말이 안 되는 근무시간이 출근해도 계속 뜨던 문제 해결)
                    val rawDayNet = if (sameDayLive) prefs.getLong("work_day_net_ms", 0L) else 0L
                    val dayNetPrev = if (rawDayNet > 16L * 3600000L) {
                        prefs.edit().putLong("work_day_net_ms", 0L).putLong("work_day_gross_ms", 0L).apply(); 0L
                    } else rawDayNet
                    val curNet = if (!active) 0L else ((nowTick - workStart) - pausedTotal - (if (paused) nowTick - pauseStart else 0L)).coerceAtLeast(0L)
                    val workedMs = dayNetPrev + curNet
                    val workedMin = workedMs / 60000L
                    val hh = workedMin / 60; val mm = workedMin % 60
                    val workedHours = workedMs.toDouble() / 3600000.0
                    // [버그수정] 시간당/㎞당 매출은 '하루 매출(당일 첫 출근 기준)'을 '하루 근무시간'으로 나눔.
                    // (짧은 세션 하나로 나눠 시간당 수백만원 나오던 버그는 하루 누적시간으로 방지)
                    // [시간당매출 정정] 이전엔 '출근 후 매출'(총매출-출근시점매출)만 나눠서, 출근 전 자동기록분이 빠져 낮게 나왔음.
                    //  → 오늘 총매출 ÷ 하루 근무시간으로 통일(오늘 매출 카드와 일치). '짧은 세션 수백만원' 버그는 하루 누적시간(workedHours)으로 이미 방지됨.
                    val sessionFare = todayFare.coerceAtLeast(0)
                    // 근무 구간 기준 시간당(정지 제외). 구간이 없거나 실패하면 null → 아래에서 예전 방식 폴백.
                    var segRate by remember(refreshKey) { mutableStateOf<com.callradar.app.WorkRate.Rate?>(null) }
                    LaunchedEffect(refreshKey, userId, workedMs / 60000L, active, paused, todayFare) {   // [호출폭주] 밀리초 키는 1초마다 재실행된다(실측 분당 170회). 분 단위면 화면 값은 같고 호출만 1/60 로 준다. 단 출근·퇴근·휴식·재개·금액변경은 분을 기다리지 않고 즉시 갱신해야 하므로 그 키를 같이 건다.
                        segRate = com.callradar.app.WorkRate.ofSegments(context, userId)
                    }
                    // ══════════════════════════════════════════════════════
                    // [2026-08-28 유저제보 103] "시매 오류가 있는 것 같아요"
                    //   근무 38분·1콜인데 시간당 매출 33,199원이 찍혔다. 산술은 맞지만 의미가 없다.
                    //   그 기사의 7일 실측 시간당은 27,615원이다(서버 stats2).
                    //
                    //   원인 둘:
                    //    ① 가드가 workedHours > 0.05, 즉 **3분**이었다. 주석엔 "짧은 세션 폭주는 방지됨"이라
                    //       적혀 있었지만 실제로는 무방비였다. 3분에 첫 콜 21,200원이면 424,000원이 찍힌다.
                    //    ② **분자와 분모의 기간이 다르다.** 분자는 오늘 총매출(자동기록·출근 전 것 포함),
                    //       분모는 출근 이후 세션시간. 자동기록으로 20만원 쌓인 뒤 출근을 3분 전에 누르면
                    //       시간당 3,992,015원이 나온다. 이건 표본 문제가 아니라 계산이 틀린 것이다.
                    //
                    //   고침: 분모를 **활동시간**(운행이 있었던 시의 개수, 서버 /api/today activeHours)으로.
                    //     출근 버튼과 무관해서 안 눌러도·늦게 눌러도 분자와 기간이 어긋나지 않는다.
                    //     출근을 눌렀다면 그 시간과 합집합(더 긴 쪽)을 쓴다.
                    //   1시간 미만이면 숫자를 만들지 않고 "1시간 후"로 둔다 —
                    //     "—"나 "집계 중"은 고장으로 의심받는다(왜 없는지·언제 나오는지를 못 준다).
                    // ══════════════════════════════════════════════════════
                    /* [2026-09-03 유저 108 제보] 일시정지한 시간이 분모에 남아 있었다.
                     *  `maxOf(근무시간, 활동시간)` 에서 활동시간은 정지를 모르므로, 정지로 근무시간이 줄면
                     *  활동시간이 이겨 정지 구간이 그대로 분모에 남았다(실측 -56%).
                     *  이제 근무 구간(정지 제외)과 **그 구간 안의 매출**로 기간을 맞춘다 → WorkRate. */
                    /* ★★ [2026-09-10 유저 103] 시간당과 km당이 **서로 다른 분자**를 쓰고 있었다.
                     *   perHour 는 근무구간 매출(35,300), perKm 은 오늘 총매출(52,600).
                     *   같은 카드에 "근무 밖 17,300원 제외"라 써 놓고 아래 칸은 포함했다 → km당 49% 과대.
                     *   경위: 09-03 에 perHour 의 분자를 바꾸면서 두 줄 아래 perKm(08-10 그대로)을 안 봤다.
                     *   → 이제 분자를 **WorkMetrics 가 한 번만 정하고 둘 다 그걸로 만든다.**
                     *     한쪽만 바꾸는 것이 구조적으로 불가능해진다. */
                    val distKm = workDist / 1000f
                    val metricSnap = segRate?.let {
                        com.callradar.app.WorkMetrics.Snap(it.fare, it.workedMs, distKm, false)
                    } ?: com.callradar.app.WorkMetrics.Snap(
                        sessionFare,
                        (maxOf(workedHours, todayActiveHours.toDouble()) * 3_600_000.0).toLong(),
                        distKm, true
                    )
                    /* ★ 앱이 자기 숫자를 검산한다. 이번 사고에서 제일 아픈 건 한 카드 안에
                     *   '1시간 41분' 과 '÷ 10시간 53분' 이 붙어 있었는데 앱이 모순인 줄 몰랐다는 것이다.
                     *   알아챈 건 기사였다. 어긋나면 숫자를 감추고 서버에 남긴다. */
                    val metricBad = com.callradar.app.WorkMetrics.mismatch(metricSnap, workedMs)
                    LaunchedEffect(metricBad) {
                        metricBad?.let { com.callradar.app.WorkMetrics.report(context, it) }
                    }
                    val perHour = if (metricBad != null) -2 else (metricSnap.perHour ?: -1)
                    // km당 매출도 같은 이유. 분모가 '이동 거리·탭 초기화' 버튼으로 언제든 0이 되므로
                    //  0.3km 하한은 사실상 없는 것과 같았다(리셋 직후 310m 이동 시 645,161원/km).
                    val perKm = if (metricBad != null) -2 else (metricSnap.perKm ?: -1)
                    /* [2026-11-18] 근무가 비정상적으로 길면 **먼저 말한다.**
                     *  실측: 11/17 에 19시간 01분이 떠 있었다. 어제 퇴근을 놓쳐서 전날 세션에
                     *  오늘 운행이 얹힌 것인데, 화면은 그 숫자를 그냥 보여줬다.
                     *  한 사람이 19시간 연속 운전할 수는 없다 — 앱이 알면서 가만있을 이유가 없다.
                     *  서버는 20시간 넘는 세션을 이미 영업일 계산에서 빼고 있었다. 화면만 조용했다.
                     *  16시간으로 잡은 건 택시 하루 최장이 대개 12~15시간이라,
                     *  그보다 길면 "길다"가 아니라 "뭔가 잘못됐다" 쪽이기 때문이다. */
                    if (active && !paused && workStart > 0L) {
                        val shiftHours = (System.currentTimeMillis() - workStart) / 3600000.0
                        if (shiftHours >= 16.0) {
                            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF241A0E)),
                                shape = RoundedCornerShape(14.dp)) {
                                Column(Modifier.padding(14.dp)) {
                                    Text("\u26A0\uFE0F 퇴근을 놓치신 것 같아요", fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold, color = accent)
                                    Text(SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date(workStart)) +
                                         "부터 ${shiftHours.toInt()}시간째 근무 중입니다.\n" +
                                         "퇴근을 누르면 이 시간이 그대로 기록돼요 — 맞지 않으면 지금 마감해 주세요.",
                                        fontSize = 11.5.sp, color = Color(0xFFD9C3A4), lineHeight = 17.sp,
                                        modifier = Modifier.padding(top = 3.dp))
                                }
                            }
                        }
                    }
                    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column {
                                    Text(if (!active) "근무 세션" else if (paused) "휴식 중 ☕" else "근무 중 🟢", fontSize = 12.sp, color = muted)
                                    Text(if (!active) "출근을 눌러 시작" else String.format("%d시간 %02d분", hh, mm), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = if (!active) muted else AppTheme.text)
                                }
                                if (active) Column(horizontalAlignment = Alignment.End) {
                                    Text("시간당 매출", fontSize = 11.sp, color = muted)
                                    // 1시간 미만이면 숫자 대신 언제 나오는지를 준다.
                                    // [2026-11-18] "확인 필요"는 고장으로 읽힌다 — 없다는 표시와 이유를 나눈다.
                                    Text(if (perHour >= 0) "${String.format("%,d", perHour)}원"
                                         else if (perHour == -2) "—" else "1시간 후",
                                        fontSize = if (perHour >= 0) 20.sp else 15.sp,
                                        fontWeight = FontWeight.Bold, color = if (perHour >= 0) accent else muted)
                                    // 왜 숫자가 없는지를 밝힌다("—"나 "집계 중"은 고장으로 의심받는다 · 정관)
                                    if (perHour == -2) Text("근무 시간과 매출 구간이 어긋나요 — 마감하면 계산돼요",
                                        fontSize = 10.sp, color = muted)
                                    /* ★ [2026-09-06 유저 108] "영업 시작하고 멈춤 누르지도 않았는데 시간당 매출이 맞지 않습니다.
                                     *   단순히 화면에 보이는 근무중 시간을 현재 매출로 계산하면 파악하기 쉬울 것 같습니다."
                                     *
                                     *  계산은 의도대로 돌고 있었다(근무구간 매출 ÷ 정지 뺀 근무시간).
                                     *  진짜 문제는 **기사가 검산할 수 없다**는 것이었다 —
                                     *  화면엔 '오늘 매출'과 '근무 N시간'만 보이는데, 시간당의 분자는 그 '오늘 매출'이 아니다.
                                     *  (퇴근 후 운행·일시정지 중 운행은 근무구간 밖이라 분자에서 빠진다)
                                     *  기사가 암산하면 절대 안 맞으니 "틀렸다"고 느끼는 게 당연하다.
                                     *
                                     *  숫자를 바꾸는 대신 **근거를 보여준다.** 맞고 틀리고를 떠나
                                     *  검산이 안 되는 지표는 신뢰를 못 얻는다. */
                                    // ★ 근거도 화면에 뜬 숫자와 **같은 값**에서 뽑는다(metricSnap).
                                    //   근거와 결과가 다른 출처면 검산이 또 안 맞는다 — 이번 사고의 뿌리다.
                                    if (!metricSnap.fallback && metricBad == null && perHour >= 0) {
                                        val m = (metricSnap.workedMs / 60000L)
                                        Text("${String.format("%,d", metricSnap.fare)}원 ÷ ${m / 60}시간 ${m % 60}분",
                                            fontSize = 10.sp, color = muted)
                                        // 근무 밖 운행이 있으면 왜 상단 매출과 다른지 한 줄로 밝힌다.
                                        val outside = todayFare - metricSnap.fare
                                        if (outside > 0) Text("근무 밖 ${String.format("%,d", outside)}원 제외",
                                            fontSize = 10.sp, color = muted)
                                    }
                                }
                            }
                            // [근무 구간] 일시정지로 나뉜 실제 근무 구간 — "06:00~11:00 · 15:00~23:00"
                            //  위 '근무 중 N시간'은 휴식을 뺀 순수 근무시간이고, 아래는 그게 어떻게 나뉘었는지 보여준다.
                            if (active) {
                                val segTxt = remember(nowTick, paused) {
                            com.callradar.app.WorkSegments.ensureOpened(context)   // 자동출근으로 시작된 세션도 구간이 생기게
                            com.callradar.app.WorkSegments.format(context)
                        }
                                if (segTxt.contains("·")) {
                                    val restM = remember(nowTick, paused) { com.callradar.app.WorkSegments.restMin(context) }
                                    Spacer(Modifier.height(6.dp))
                                    Text(segTxt, fontSize = 12.sp, color = accent, fontWeight = FontWeight.Bold)
                                    if (restM > 0) Text("휴식 ${restM / 60}시간 ${restM % 60}분은 근무시간에서 빠졌어요", fontSize = 10.sp, color = muted)
                                }
                                // [v93 자동 재개 알림] 일시정지는 기사가 명시적으로 누른 것이다. 앱이 대신 풀었으면 반드시 밝히고,
                                //  되돌릴 길을 준다. 예전엔 toast 하나가 전부라 운전 중엔 못 봤고, 근무시간이 조용히 부풀었다.
                                val autoResumeAt = remember(nowTick, paused) { com.callradar.app.WorkResume.pendingAt(context) }
                                if (autoResumeAt > 0L) {
                                    val hhmm = remember(autoResumeAt) {
                                        java.text.SimpleDateFormat("HH:mm", java.util.Locale.KOREA)
                                            .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }
                                            .format(java.util.Date(autoResumeAt))
                                    }
                                    val why = remember(nowTick) { com.callradar.app.WorkResume.reason(context) }
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth()
                                            .background(AppTheme.surface2, RoundedCornerShape(10.dp))
                                            .padding(vertical = 8.dp, horizontal = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("$hhmm 자동 재개됨", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = accent)
                                            Text(
                                                if (why.isBlank()) "휴식이 끝났어요" else "$why 으로 휴식이 끝났어요",
                                                fontSize = 10.sp, color = muted
                                            )
                                        }
                                        TextButton(onClick = {
                                            if (com.callradar.app.WorkResume.undo(context)) {
                                                // prefs가 진실 — 되돌린 값을 다시 읽어 화면 상태를 맞춘다
                                                pausedTotal = prefs.getLong("work_paused_total", 0L)
                                                pauseStart = prefs.getLong("work_pause_start", 0L)
                                                nowTick = System.currentTimeMillis()
                                                stopMeter()
                                            }
                                        }) { Text("되돌리기", fontSize = 12.sp, color = accent, fontWeight = FontWeight.Bold) }
                                        TextButton(onClick = {
                                            com.callradar.app.WorkResume.clear(context); nowTick = System.currentTimeMillis()
                                        }) { Text("확인", fontSize = 12.sp, color = muted) }
                                    }
                                }
                            }
                            if (active && distEnabled) {
                                Spacer(Modifier.height(10.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Box(modifier = Modifier.weight(1f).background(AppTheme.surface2, RoundedCornerShape(10.dp)).clickable { showDistReset = true }.padding(vertical = 8.dp, horizontal = 10.dp)) {
                                        Column {
                                            Text("이동 거리 · 탭 초기화", fontSize = 10.sp, color = muted)
                                            Text(String.format("%.1f km", distKm), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                        }
                                    }
                                    Box(modifier = Modifier.weight(1f).background(AppTheme.surface2, RoundedCornerShape(10.dp)).padding(vertical = 8.dp, horizontal = 10.dp)) {
                                        Column {
                                            Text("km당 매출", fontSize = 10.sp, color = muted)
                                            Text(if (perKm >= 0) "${String.format("%,d", perKm)}원"
                                                 else if (perKm == -2) "확인 필요" else "5km 후",
                                                fontSize = if (perKm >= 0) 16.sp else 13.sp,
                                                fontWeight = FontWeight.Bold, color = if (perKm >= 0) green else muted)
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            // [v23] 근무시간 자동마감 설정 — 탭하면 프리셋 순환(꺼짐/10/12/15/18/24시간)
                            run {
                                val presets = listOf(0, 10, 12, 15, 18, 24)
                                Row(modifier = Modifier.fillMaxWidth().background(AppTheme.surface2, RoundedCornerShape(10.dp)).clickable {
                                    val idx = presets.indexOf(maxHours).let { if (it < 0) 0 else it }
                                    val nv = presets[(idx + 1) % presets.size]
                                    maxHours = nv; prefs.edit().putInt("work_max_hours", nv).putBoolean("work_max_hours_set", true).apply()
                                    if (active) { if (nv > 0) com.callradar.app.WorkAutoEnd.schedule(context, workStart, nv) else com.callradar.app.WorkAutoEnd.cancel(context) }
                                }.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("🛌 근무시간 자동마감(깜빡 방지)", fontSize = 12.sp, color = muted)
                                    Text(if (maxHours > 0) "${maxHours}시간 후" else "꺼짐 · 탭해서 설정", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (maxHours > 0) accent else muted)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            // [#103 수정] 영업일 시작시각 — 예전엔 탭할 때마다 값이 즉시 순환(0→4→5→6)돼서
                            //  실수 탭 한 번에 매출 귀속 기준이 바뀌고, 10시 등 순환 밖 설정값은 소리없이 날아갔음.
                            //  이제 탭하면 선택 다이얼로그(0~12시)로 확인 후 변경.
                            run {
                                var dsh by remember { mutableStateOf(prefs.getInt("day_start_hour", 0)) }
                                var showDshDlg by remember { mutableStateOf(false) }
                                Row(modifier = Modifier.fillMaxWidth().background(AppTheme.surface2, RoundedCornerShape(10.dp)).clickable { showDshDlg = true }
                                    .padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("📅 영업일 시작시각(자정 넘김 귀속)", fontSize = 12.sp, color = muted)
                                    Text(if (prefs.getBoolean("day_start_set", false)) (if (dsh == 0) "자정(0시)" else "${dsh}시") + " · 탭변경" else "미설정 · 탭해서 설정", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (prefs.getBoolean("day_start_set", false)) accent else muted)
                                }
                                if (showDshDlg) DayStartDialog(onDismiss = { showDshDlg = false }, onSaved = { dsh = it })   // [영업일 단일화] 공용 다이얼로그
                            }
                            Spacer(Modifier.height(10.dp))
                            if (!active) {
                                Button(onClick = { val t = System.currentTimeMillis(); workStart = t; pausedTotal = 0L; pauseStart = 0L; nowTick = t
                                    // [v41] 같은 영업일 재출근이면 당일 누적(거리·시작요금·시간) 유지 → 이어서 근무. 새 영업일이면 리셋.
                                    val dayKey = workDayKey(); val newDay = prefs.getLong("work_day_key", 0L) != dayKey
                                    // [km폭주 수정③] meter_local=true → 이 폰이 미터 소유자(로컬 출근). pull은 미터 안 켜므로 소유폰만 거리 누적.
                                    val e = prefs.edit().putLong("work_start", t).putLong("work_paused_total", 0L).putLong("work_pause_start", 0L).putInt("work_start_fare", todayFare).putBoolean("meter_local", true)
                                    if (newDay) { e.putLong("work_day_key", dayKey).putLong("work_day_net_ms", 0L).putLong("work_day_gross_ms", 0L).putInt("work_day_start_fare", todayFare).putFloat("work_distance_m", 0f) }
                                    e.apply()
                                    workDist = if (newDay) 0f else prefs.getFloat("work_distance_m", 0f)
                                    // [근무 구간] 새 영업일이면 어제 구간 비우고, 출근 시각으로 첫 구간 열기
                                    if (newDay) com.callradar.app.WorkSegments.clear(context)
                                    com.callradar.app.WorkResume.clear(context)   // [v93] 새 출근 → 지난 자동 재개 안내는 끝난 얘기
                                    com.callradar.app.WorkSegments.open(context, t)
                                    pushWorkSession(t, 0L, 0L, todayFare); com.callradar.app.Telemetry.log(context, "shift_start", "home"); com.callradar.app.WorkAutoEnd.schedule(context, t, maxHours)
                                    // [2026-11-29] 출근 → 플로팅 띄우기 (설정이 켜져 있을 때만)
                                    com.callradar.app.AccStartGuard.check(context)   // [2026-12-07] 자동기록 꺼진 채 출근 → 하루 한 번 안내
                                    try { com.callradar.app.FloatingTripService.showIfWanted(context, "출근 버튼") } catch (e: Exception) {}; com.callradar.app.TimingLog.send(context, "shift_start"); if (distEnabled) startMeter(); if (prefs.getBoolean("voice_on", false) && homeBrief.isNotBlank()) homeTts?.speak(homeBrief, TextToSpeech.QUEUE_FLUSH, null, "brief") }, modifier = Modifier.fillMaxWidth().height(48.dp), colors = ButtonDefaults.buttonColors(containerColor = green), shape = RoundedCornerShape(12.dp)) { Text("🟢 출근 (근무 시작)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp) }
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(onClick = {
                                        val t = System.currentTimeMillis()
                                        com.callradar.app.WorkResume.clear(context)   // [v93] 기사가 직접 눌렀으면 자동 재개 안내는 의미가 없다
                                        if (paused) { pausedTotal += (t - pauseStart); pauseStart = 0L; nowTick = t; prefs.edit().putLong("work_paused_total", pausedTotal).putLong("work_pause_start", 0L).apply()
                                            com.callradar.app.WorkSegments.open(context, t)   // [근무 구간] 재개 → 새 구간
                                            pushWorkSession(workStart, pausedTotal, 0L, prefs.getInt("work_start_fare", 0)); if (distEnabled) startMeter() }
                                        else { pauseStart = t; prefs.edit().putLong("work_pause_start", t).apply()
                                            com.callradar.app.WorkSegments.close(context, t)  // [근무 구간] 일시정지 → 구간 닫기
                                            pushWorkSession(workStart, pausedTotal, t, prefs.getInt("work_start_fare", 0)); stopMeter() }
                                    }, modifier = Modifier.weight(1f).height(46.dp), shape = RoundedCornerShape(10.dp)) { Text(if (paused) "▶ 근무 재개" else "☕ 휴식", color = accent, fontWeight = FontWeight.Bold) }
                                    Button(onClick = { showEndConfirm = true }, modifier = Modifier.weight(1f).height(46.dp), colors = ButtonDefaults.buttonColors(containerColor = red), shape = RoundedCornerShape(10.dp)) { Text("🔴 퇴근", color = Color.White, fontWeight = FontWeight.Bold) }
                                }
                            }
                            /* [호출료] 안 채운 게 남아 있으면 한 줄 남긴다. 누르면 그 자리에서 넣는다.
                             *  카드가 아니라 한 줄인 이유 — 매일 뜨는 것이라 크면 방해가 된다. */
                            if (callFeeItems.isNotEmpty() || tollFeeItems.isNotEmpty()) {
                                TextButton(onClick = { showCallFee = true }, modifier = Modifier.align(Alignment.CenterHorizontally), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                                    val lab = when {
                                        callFeeItems.isEmpty() -> "🛣️ 통행료 ${tollFeeItems.size}건 비어 있어요 — 넣기"
                                        tollFeeItems.isEmpty() -> "🚕 호출료 ${callFeeItems.size}건 비어 있어요 — 넣기"
                                        else -> "🚕 호출료 ${callFeeItems.size}건 · 🛣️ 통행료 ${tollFeeItems.size}건 — 넣기"
                                    }
                                    Text(lab, fontSize = 12.sp, color = accent, fontWeight = FontWeight.Bold)
                                }
                            }
                            // [v41] 지난 근무 기록 보기/공유 진입 — 퇴근 후 자정이 지나도 과거 세션을 다시 공유
                            TextButton(onClick = { showPastSessions = true }, modifier = Modifier.align(Alignment.CenterHorizontally), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("📋 지난 근무 기록", fontSize = 12.sp, color = muted) }
                        }
                    }
                    /* [2026-12-07] 퇴근 상태에서도 호출료·통행료 빈칸 한 줄 — 예전엔 출근 중 카드 안에서만 보여 자동퇴근 기사는 못 봤다. */
                    if (workStart == 0L && (callFeeItems.isNotEmpty() || tollFeeItems.isNotEmpty())) {
                        TextButton(onClick = { showCallFee = true }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                            val lab = when {
                                callFeeItems.isEmpty() -> "🛣️ 통행료 ${tollFeeItems.size}건 비어 있어요 — 넣기"
                                tollFeeItems.isEmpty() -> "🚕 호출료 ${callFeeItems.size}건 비어 있어요 — 넣기"
                                else -> "🚕 호출료 ${callFeeItems.size}건 · 🛣️ 통행료 ${tollFeeItems.size}건 — 넣기"
                            }
                            Text(lab, fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            // [v32] 🏢 회사 프로필 기반 예상 기사몫 (법인 + 활성 프로필 있을 때만). 홈 순수익 계산과 별개 표시(무손상).
            // [4-A] 개인택시(personal)는 사납금이 없으므로 이 카드를 표시하지 않는다(정관 도메인 규칙).
            // [금액중복 정리] 예상 기사몫 금액은 아래 '예상 월급 수령액' 카드와 사실상 동일값(총매출−사납) → 큰 금액 중복.
            //  여기선 큰 금액을 빼고 '회사 급여 계산기 바로가기'로만. 금액은 아래 월급 카드 하나만 표시.
            run {
                val ap = if (isCorporate) com.callradar.app.CompanyProfile.active(prefs) else null
                if (ap != null && monthFare > 0) {
                    Card(modifier = Modifier.fillMaxWidth().clickable { com.callradar.app.CompanyProfileActivity.start(context) }, colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("🏢 ${ap.label()} · 급여 계산기", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                Text("사납 ${String.format("%,d", ap.sanapDaily * billDays)}" + (if (ap.gasBearer == "기사") " · 가스 기사부담" else " · 가스 회사부담") + " · 초과율 ${(ap.overRate * 100).toInt()}%", fontSize = 10.sp, color = muted, modifier = Modifier.padding(top = 2.dp))
                            }
                            Text("바로가기 →", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = accent)
                        }
                    }
                }
            }

            // 💰 예상 월급/순수익
            if (prefs.getBoolean("card_salary", true))
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(12.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    // 헤더: 항상 보이는 예상 실수령 (접기 토글)
                    Row(modifier = Modifier.fillMaxWidth().clickable { salaryExpanded = !salaryExpanded }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            Text("\uD83D\uDCB0 ${month}월 ${if (isCorporate) "예상 월급 수령액" else "예상 순수익"}", fontSize = 12.sp, color = muted)
                            Text("${String.format("%,d", takeHome)}원", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = if (takeHome > 0) green else red)
                        }
                        Text(if (salaryExpanded) "\u25B2" else "\u25BC", fontSize = 14.sp, color = muted)
                    }
                    // 펼침: 계산 내역
                    androidx.compose.animation.AnimatedVisibility(visible = salaryExpanded) {
                        Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            HorizontalDivider(color = Color(0xFF374151))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(if (isCorporate) "카드/플랫폼 매출" else "매출", fontSize = 12.sp, color = muted)
                                Text("${String.format("%,d", if (isCorporate && !cashToCompany) monthCard else monthFare)}원", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = green)
                            }
                            if (isCorporate && sanapTotal > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("사납금 (${String.format("%,d", dailySanap)} × ${billDays}일)", fontSize = 12.sp, color = muted)
                                    Text("-${String.format("%,d", sanapTotal)}원", fontSize = 14.sp, color = red)
                                }
                            }
                            if (lpgMonthly > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("가스비 (설정 · ${billDays}일)", fontSize = 12.sp, color = muted)
                                    Text("-${String.format("%,d", lpgMonthly)}원", fontSize = 14.sp, color = red)
                                }
                            }
                            if (businessExpense > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("사업지출(기타)", fontSize = 12.sp, color = muted)
                                    Text("-${String.format("%,d", businessExpense)}원", fontSize = 14.sp, color = red)
                                }
                            }
                            HorizontalDivider(color = Color(0xFF374151))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(if (isCorporate) "회사 지급액" else "순수익", fontSize = 12.sp, color = muted)
                                Text("${String.format("%,d", netIncome)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (netIncome > 0) accent else red)
                            }
                            /* ★★ [2026-11-24] 재료가 비면 **틀렸다고 말한다.**
                             *  지금은 사납금 0원·유형 미설정인 채로 순수익이 맞는 척 떠 있다.
                             *  맞는 척하면 기사가 고칠 이유가 없다 — 86%가 비어 있는 이유가 이것이다.
                             *  숫자를 숨기지는 않는다. 다만 무엇이 빠졌는지 한 줄로 말한다. */
                            run {
                                val lacks = buildList {
                                    if (driverType.isBlank()) add("기사 유형")
                                    if (isCorporate && dailySanap <= 0) add("사납금")
                                    if (lpgDailyCost <= 0 && prefs.getInt("fuel_daily_measured", 0) <= 0) add("유류비")
                                }
                                if (lacks.isNotEmpty()) {
                                    Text("※ ${lacks.joinToString(" · ")}이(가) 비어 있어 추정치입니다 — 위 🚕 줄에서 채우면 정확해집니다",
                                        fontSize = 10.sp, color = Color(0xFFFBBF24), lineHeight = 14.sp)
                                }
                            }
                            if (isCorporate && !cashToCompany && monthCash > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("+ 현금(내 몫)", fontSize = 12.sp, color = muted)
                                    Text("+${String.format("%,d", monthCash)}원", fontSize = 14.sp, color = Color(0xFFFBBF24))
                                }
                            }
                            if (monthTip > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("+ 팁", fontSize = 12.sp, color = muted)
                                    Text("+${String.format("%,d", monthTip)}원", fontSize = 14.sp, color = Color(0xFFFBBF24))
                                }
                            }
                            if (miscExpense > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("잡지출", fontSize = 11.sp, color = muted)
                                    Text("-${String.format("%,d", miscExpense)}원", fontSize = 12.sp, color = Color(0xFF8B5CF6))
                                }
                            }
                            if (personalExpense > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("개인지출", fontSize = 11.sp, color = muted)
                                    Text("-${String.format("%,d", personalExpense)}원", fontSize = 12.sp, color = Color(0xFFF97316))
                                }
                            }
                            // [v19] 실급여 0: 명세서 기본급은 명목상 → 홈 실수령에 반영 안 함(안내만)
                            if (payNominalBase > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("회사 월급(명목)", fontSize = 11.sp, color = muted)
                                    Text("실지급 0", fontSize = 12.sp, color = muted)
                                }
                            }
                            // [v19] 급여명세서 공제 (법인·명세서 입력 시)
                            if (payBase > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("+ 기본급", fontSize = 11.sp, color = muted)
                                    Text("+${String.format("%,d", payBase)}원", fontSize = 12.sp, color = green)
                                }
                            }
                            if (payIns > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("4대보험", fontSize = 11.sp, color = muted)
                                    Text("-${String.format("%,d", payIns)}원", fontSize = 12.sp, color = red)
                                }
                            }
                            if (payUnion > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("조합비", fontSize = 11.sp, color = muted)
                                    Text("-${String.format("%,d", payUnion)}원", fontSize = 12.sp, color = red)
                                }
                            }
                            if (payOther > 0) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("기타공제", fontSize = 11.sp, color = muted)
                                    Text("-${String.format("%,d", payOther)}원", fontSize = 12.sp, color = red)
                                }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("실수령", fontSize = 12.sp, color = muted, fontWeight = FontWeight.Bold)
                                Text("${String.format("%,d", takeHome)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (takeHome > 0) green else red)
                            }
                            Text("\uD83D\uDCA1 설정에서 사납금·가스단가·연차를 조정하면 더 정확해져요", fontSize = 10.sp, color = muted, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }

            // [v57] 기록 설정 — 운행기록버튼·자동기록·금액자동입력 3개 토글을 카드 하나로 합침(홈 세로공간 절약).
            run {
                // [v93] refreshKey만으론 부족했다 — 권한은 앱 밖에서 바뀌는데 refreshKey는 앱 안 사건에만 오른다.
                //  설정에서 오버레이·알림접근을 켜고 돌아와도 스위치가 꺼진 그대로였다.
                //  permCheckTick(=MainActivity.onResume)을 같이 키로 걸어 돌아온 시점에 다시 읽는다.
                val permTick = com.callradar.app.MainActivity.permCheckTick.value
                var floatingOn by remember(refreshKey, permTick) { mutableStateOf(prefs.getBoolean("floating_on", false)) }
                val showAuto = (
                    // [구글플레이 자동화 도전 2026-08-28]
                    //  · onestore: 지금까지대로 관리자·권한 부여자에게만 노출.
                    //  · play    : 권한 게이트 없이 누구에게나 보인다.
                    //    구글 심사자는 계정 권한이 없으므로, 게이트를 두면 고지·동의 화면에
                    //    **도달할 방법이 없어** 심사 자체가 불가능하다. 구글 요건에도
                    //    "일반 사용 과정에서 보여야 하고 메뉴를 헤집게 하면 안 된다"가 있다.
                    //    비공개 테스트 트랙은 초대한 사람만 받으므로 노출 위험은 없다.
                    if (com.callradar.app.BuildConfig.FLAVOR == "play") true
                    else (acctAdmin || acctEntitled)
                )
                var autoRec by remember(refreshKey, permTick) { mutableStateOf(prefs.getBoolean("auto_record_on", false)) }
                var showAutoSetup by remember { mutableStateOf(false) }
                // [v53 #103/#124] 업데이트 후 삼성 '제한된 설정'으로 접근성이 꺼진 경우 자동 감지 → 설정 안내 자동 표시.
                LaunchedEffect(refreshKey, permTick) {
                    /* [2026-11-29] 첫 실행 화면(FirstRunSetup)이 떠 있는 동안에는 띄우지 않는다.
                     *  둘이 겹치면 신규 기사가 처음 보는 화면이 팝업 두 장이 된다 —
                     *  첫 실행을 '하나만'으로 줄인 이유가 통째로 무너진다. */
                    val firstRunPending = !prefs.getBoolean("first_run_setup_done", false)
                    if (showAuto && !firstRunPending) {
                        val accNow = (android.provider.Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: "").contains("com.callradar.app/com.callradar.app.NaviIntentReceiver")
                        if (autoRec && !accNow) { if (!com.callradar.app.AdvProtect.explainIfBlocked(context)) showAutoSetup = true }
                    }
                }
                val showNotif = Config.NOTIF_CAPTURE_ENABLED && prefs.getBoolean("card_notif", true)
                var capOn by remember(refreshKey, permTick) { mutableStateOf(prefs.getBoolean("notif_capture_on", false) && isNotifAccessGranted()) }
                val anyOn = floatingOn || (showAuto && autoRec) || (showNotif && capOn)
                fun divider() = Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(1.dp)
                Card(colors = CardDefaults.cardColors(containerColor = if (anyOn) green.copy(alpha = 0.10f) else AppTheme.card), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        // ── 운행 기록 버튼
                        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(if (floatingOn) "🟢 운행 기록 버튼 켜짐" else "🚕 운행 기록 버튼", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                Text("시작·완료 두 번이면 기록 끝", fontSize = 11.sp, color = muted)
                            }
                            Switch(checked = floatingOn, onCheckedChange = { on ->
                                onToggleFloating(on)
                                floatingOn = if (on) isOverlayGranted() else false
                                com.callradar.app.Telemetry.log(context, if (on) "floating_on" else "floating_off", "home")
                            })
                        }
                        // ── 자동 기록 (관리자)
                        if (showAuto) {
                            Box(modifier = divider().background(AppTheme.surface2))
                            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f).clickable { showAutoSetup = true }) {
                                    // [구글플레이 심사 2026-08-28] play 빌드에서는 "(관리자)" 표기를 뺀다.
                                //  원스토어는 실제로 권한을 받은 기사만 쓰므로 그 표기가 맞지만,
                                //  플레이 심사자가 보면 "관리자 전용 기능인데 왜 일반 사용자에게
                                //  접근성 권한을 요구하나"로 읽혀 반려 사유가 된다.
                                //  또 부제에 접근성을 쓴다는 사실을 먼저 밝혀, 심사자가 이 줄에서
                                //  바로 고지 화면으로 이어지는 흐름을 알아보게 한다.
                                /* [2026-09-03 유저 103] 예전엔 prefs 만 보고 "켜짐"이라 했다. OS 에서 접근성이 꺼져도
                                 *  화면은 계속 "켜짐"이라 말해서, 기사가 켜져 있다고 믿고 운행했다.
                                 *  이제 **OS 실제 상태**가 아니면 켜졌다고 하지 않는다. */
                                val accBroken = com.callradar.app.AccessibilityState.isBroken(context)
                                Text(
                                    if (accBroken) "⚠️ 자동 기록이 꺼져 있어요 · 눌러서 켜기"
                                    else if (com.callradar.app.BuildConfig.FLAVOR == "play")
                                        (if (autoRec) "🤖 자동 기록 켜짐" else "🤖 자동 기록")
                                    else (if (autoRec) "🤖 자동 기록 켜짐 (관리자)" else "🤖 자동 기록 (관리자)"),
                                    fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                    color = if (accBroken) Color(0xFFEF4444) else AppTheme.text)
                                    Text(
                                    if (com.callradar.app.BuildConfig.FLAVOR == "play")
                                        "택시앱 화면을 읽어 운행·요금을 자동 기록합니다 (접근성 서비스 · 켤 때 안내와 동의)"
                                    else "택시앱 운행·요금 자동 기록 (탭: 설정 점검)",
                                    fontSize = 11.sp, color = muted)
                                }
                                Switch(checked = autoRec, onCheckedChange = { on ->
                                    // [v94 접근성 공개·동의] 켤 때는 반드시 명시적 공개 화면을 먼저 거친다.
                                    //  구글 정책: 접근성 도구가 아닌 앱은 '일반 사용 과정에서' 공개·동의를 보여야 한다.
                                    //  동의 전에는 auto_record_on 을 켜지 않는다 — 동의 화면이 직접 켠다.
                                    if (on && com.callradar.app.AutoRecordConsentActivity.needed(context)) {
                                        autoRec = false
                                        com.callradar.app.AutoRecordConsentActivity.start(context)
                                        return@Switch
                                    }
                                    autoRec = on
                                    // [v56] auto_record_touched: 유저가 토글을 한 번이라도 만지면 그 선택이 유일 기준(auto_free_open 무시) → OFF면 진짜 OFF.
                                    prefs.edit().putBoolean("auto_record_on", on).putBoolean("auto_record_touched", true).apply()
                                    if (on) showAutoSetup = true
                                    else try { context.stopService(Intent(context, com.callradar.app.LocationTrackingService::class.java)) } catch (e: Exception) {}
                                    com.callradar.app.Telemetry.log(context, if (on) "auto_record_on" else "auto_record_off", "home")
                                })
                            }
                        }
                        // ── 금액 자동 입력 (베타)
                        if (showNotif) {
                            Box(modifier = divider().background(AppTheme.surface2))
                            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f).clickable {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://search?q=택시투데이")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                    catch (e: Exception) { try { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/search?q=택시투데이&c=apps")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e2: Exception) {} }
                                }) {
                                    Text(if (capOn) "💰 금액 자동 입력 켜짐" else "💰 금액 자동 입력 (베타)", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                    Text("카드결제 알림 금액 자동 입력 (탭: 택시투데이 설치)", fontSize = 11.sp, color = muted)
                                }
                                Switch(checked = capOn, onCheckedChange = { on ->
                                    prefs.edit().putBoolean("notif_capture_on", on).apply()
                                    onToggleNotifCapture(on)
                                    capOn = if (on) isNotifAccessGranted() else false
                                    com.callradar.app.Telemetry.log(context, if (on) "notif_capture_on" else "notif_capture_off", "home")
                                })
                            }
                        }
                    }
                }
                if (showAutoSetup) com.callradar.app.screen.AutoRecordSetupDialog(context) {
                    showAutoSetup = false
                    val acc = (android.provider.Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: "").contains("com.callradar.app/com.callradar.app.NaviIntentReceiver")
                    if (acc) try { ContextCompat.startForegroundService(context, Intent(context, com.callradar.app.LocationTrackingService::class.java)) } catch (e: Exception) {}
                }
            }

            // [v23] 조용한 안전망 — 오늘 금액 미입력 운행이 있으면 살짝만 알림(조르지 않음, 한 번 탭으로 채우러 이동)
            if (noFareCount > 0) {
                Card(colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.12f)), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).clickable { onNavTab(2) }) {
                    Row(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("🧾", fontSize = 18.sp)
                        Spacer(Modifier.width(10.dp))
                        Text("금액 안 넣은 운행 ${noFareCount}건 있어요", fontSize = 13.sp, color = AppTheme.text, modifier = Modifier.weight(1f))
                        Text("채우기 ›", fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // [v21] 오늘 브리핑 한 줄 (온/오프: card_brief)
            if (prefs.getBoolean("card_brief", true)) {
                HomeBriefCard(userId = userId, refreshKey = refreshKey, card = card, accent = accent, muted = muted, onBrief = { homeBrief = it })
            }

            // [v20] 내 지역 수요 정보 (Tier0 공식데이터 + AI 비서 게이트)
            EventHomeCard(prefs = prefs, refreshKey = refreshKey, card = card, accent = accent, muted = muted)

            // 플랫폼별 매출
            if (prefs.getBoolean("card_platform", false) && platformStats.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(12.dp)) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("플랫폼별 매출", fontSize = 12.sp, color = muted, modifier = Modifier.padding(bottom = 8.dp))
                        val feeKakao = feeRateFloat(prefs, "fee_kakao")   // [v17] 소수점 수수료
                        val feeUber = feeRateFloat(prefs, "fee_uber")
                        val feeTmoney = feeRateFloat(prefs, "fee_tmoney")
                        platformStats.forEach { stat ->
                            val feeRate = when { stat.platform.contains("카카오") -> feeKakao; stat.platform.contains("우버") -> feeUber; stat.platform.contains("티머니") -> feeTmoney; else -> 0f }
                            val netFare = (stat.totalFare * (100.0 - feeRate) / 100.0).toInt()
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(stat.platform, fontSize = 13.sp, color = AppTheme.text)
                                    Text("${stat.count}건", fontSize = 12.sp, color = muted)
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("${String.format("%,d", stat.totalFare)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = green)
                                    if (feeRate > 0f) { Text("실수령 ${String.format("%,d", netFare)}원 (${fmtFee(feeRate)}%)", fontSize = 10.sp, color = accent) }
                                }
                            }
                        }
                    }
                }
            }

            // [v21] 튜닝 홈 2단계 — 커스텀 바로가기 블록 (추가/제거/순서변경). 온오프: home_shortcuts
            if (prefs.getBoolean("home_shortcuts", true)) {
                val registry = listOf(
                    Triple("gas", "⛽", "가스"), Triple("elec", "🔌", "전기"),
                    Triple("expense", "🧾", "지출촬영"),
                    Triple("track", "🗺️", "운행궤적"),
                    Triple("import", "📥", "가져오기"), Triple("records", "📋", "기록"),
                    Triple("airport", "✈️", "공항"), Triple("namecard", "📇", "명함"),
                    Triple("ai", "🤖", "AI비서"), Triple("events", "📅", "이벤트"),
                    Triple("bookings", "🚕", "예약"), Triple("stats", "📊", "분석"),
                    Triple("ranking", "🏆", "랭킹"),
                    Triple("settings", "⚙️", "기사설정"), Triple("more", "⋯", "더보기")
                )
                var blockCsv by remember { mutableStateOf(prefs.getString("home_blocks", "gas,elec,expense,records,import,more") ?: "gas,elec,expense,records,import,more") }
                // [v32] 기존 사용자 홈에 '지출촬영' 1회 자동 추가(레이아웃 보존 + 한 칸만 추가)
                LaunchedEffect(Unit) {
                    if (!prefs.getBoolean("home_expense_migrated", false)) {
                        val cur = prefs.getString("home_blocks", null)
                        if (cur != null && !cur.split(",").contains("expense")) {
                            val l = cur.split(",").toMutableList(); l.add(minOf(2, l.size), "expense")
                            val nv = l.joinToString(","); prefs.edit().putString("home_blocks", nv).apply(); blockCsv = nv
                        }
                        prefs.edit().putBoolean("home_expense_migrated", true).apply()
                    }
                }
                var blockEdit by remember { mutableStateOf(false) }
                val order = blockCsv.split(",").map { it.trim() }.filter { id -> registry.any { it.first == id } }
                val save: (List<String>) -> Unit = { l -> blockCsv = l.joinToString(","); prefs.edit().putString("home_blocks", blockCsv).apply() }
                val runBlock: (String) -> Unit = { id ->
                    when (id) {
                        "gas" -> com.callradar.app.ReceiptScanActivity.start(context, "가스")
                        "elec" -> com.callradar.app.ReceiptScanActivity.start(context, "전기")
                        "expense" -> com.callradar.app.ReceiptScanActivity.start(context, "지출")
                        "track" -> com.callradar.app.TrackActivity.start(context)
                        "import" -> com.callradar.app.ImageImportActivity.start(context)
                        "records" -> onNavTab(2)
                        "airport" -> onNavTab(3)
                        "more" -> onNavTab(4)
                        "radar" -> onNavTab(1)
                        "namecard" -> context.startActivity(Intent(context, com.callradar.app.NameCardActivity::class.java))
                        "settings" -> onOpenSettings()
                        "ai" -> onNavMore("ai_assistant")
                        "events" -> onNavMore("events")
                        "bookings" -> onNavMore("bookings")
                        "stats" -> onNavMore("stats")
                        "ranking" -> onNavMore("ranking")
                        else -> {}
                    }
                }
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("⚡ 바로가기 (내 맘대로 꾸미기)", fontSize = 12.sp, color = muted)
                            TextButton(onClick = { blockEdit = !blockEdit }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text(if (blockEdit) "완료" else "✏️ 편집", fontSize = 11.sp, color = accent, fontWeight = FontWeight.Bold) }
                        }
                        if (!blockEdit) {
                            if (order.isEmpty()) {
                                Text("편집에서 바로가기를 추가하세요", fontSize = 11.sp, color = muted)
                            } else {
                                // [v23] 여러 개 켜도 안 짤리게 5개씩 줄바꿈(기존 단일 Row는 많이 켜면 화면 밖으로 넘쳐 안 보였음)
                                order.chunked(5).forEach { rowIds ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                                        rowIds.forEach { id ->
                                            val r = registry.first { it.first == id }
                                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { runBlock(id) }.padding(horizontal = 4.dp, vertical = 4.dp)) {
                                                Box(Modifier.size(46.dp).background(accent.copy(alpha = 0.14f), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) { Text(r.second, fontSize = 20.sp) }
                                                Spacer(Modifier.height(4.dp)); Text(r.third, fontSize = 10.sp, color = AppTheme.text)
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            registry.forEach { (id, icon, label) ->
                                val on = order.contains(id); val idx = order.indexOf(id)
                                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("$icon $label", fontSize = 13.sp, color = AppTheme.text)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (on && idx > 0) TextButton(onClick = { val m = order.toMutableList(); val t = m.removeAt(idx); m.add(idx - 1, t); save(m) }, contentPadding = PaddingValues(2.dp)) { Text("▲", color = accent) }
                                        if (on && idx >= 0 && idx < order.size - 1) TextButton(onClick = { val m = order.toMutableList(); val t = m.removeAt(idx); m.add(idx + 1, t); save(m) }, contentPadding = PaddingValues(2.dp)) { Text("▼", color = accent) }
                                        Switch(checked = on, onCheckedChange = { c -> val m = order.toMutableList(); if (c) { if (!m.contains(id)) m.add(id) } else m.remove(id); save(m) })
                                    }
                                }
                            }
                            Text("켜기/끄기 · ▲▼로 순서 · 홈에 바로 반영", fontSize = 10.sp, color = muted, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }

            // [v24 진화③] A단계 학습 플라이휠 — 앱이 스스로 금액 인식 개선 중임을 보여줌
            run {
                var accPct by remember { mutableStateOf(-1) }
                var accScored by remember { mutableStateOf(0) }
                LaunchedEffect(Unit) {
                    kotlinx.coroutines.delay(2500)   // [v24] 홈 핵심(매출 등) 먼저 로드되게 플라이휠은 뒤로 미룸
                    try {
                        val resp = withContext(Dispatchers.IO) { (URL("$SERVER_URL/api/feedback/accuracy").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000 }.inputStream.bufferedReader().readText() }
                        val rows = org.json.JSONObject(resp).optJSONArray("rows")
                        var sc = 0; var co = 0
                        for (i in 0 until (rows?.length() ?: 0)) { val o = rows!!.getJSONObject(i); if (o.optString("feature") == "amount") { sc += o.optInt("scored"); co += o.optInt("correct") } }
                        accScored = sc; if (sc >= 5) accPct = ((co * 100.0) / sc).toInt()
                    } catch (e: Exception) {}
                }
                // [v54] '정확도 %'는 우버 0원 등으로 낮게 나와 고장처럼 보였음 → 학습이 실제로 쌓이는 '누적 교정 건수'로 표시(정직·안심).
                if (accScored >= 20) {
                    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
                        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("🤖", fontSize = 24.sp, modifier = Modifier.padding(end = 12.dp))
                            Column(Modifier.weight(1f)) {
                                Text("앱이 스스로 학습 중", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                Text("누적 교정 ${String.format("%,d", accScored)}건을 반영해 인식을 개선하고 있어요", fontSize = 12.sp, color = muted)
                            }
                            Text("${String.format("%,d", accScored)}건", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = green)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }

            // [v19] 콜레이더 기사 톡방 배너 (커뮤니티 방 gsyuVMCi로 통일)
            if (prefs.getBoolean("card_notice", true))
            Card(modifier = Modifier.fillMaxWidth().clickable { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://open.kakao.com/o/gsyuVMCi"))) }, colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)), shape = RoundedCornerShape(16.dp)) {
                Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Text("💬", fontSize = 28.sp, modifier = Modifier.padding(end = 12.dp))
                    Column {
                        Text("콜레이더 기사 톡방", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                        Text("정보 공유·질문·건의 환영해요!", fontSize = 12.sp, color = Color(0xFF9CA3AF))
                    }
                }
            }

            // [v18] 홈 하단 버전 표시 — 업데이트 때마다 눈에 보이게(설정 맨 아래 대신)
            val appVersion = remember { try { context.packageManager.getPackageInfo(context.packageName, 0).versionName } catch (e: Exception) { "" } }
            Text(
                "콜레이더 v$appVersion",
                fontSize = 11.sp,
                color = muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)
            )
        }
    }
}

private fun isNaviEnabled(context: Context): Boolean {
    return try { Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)?.contains("com.callradar.app") == true } catch (e: Exception) { false }
}

// [자동기록 온보딩] 필요한 권한을 자동 감지(✅/❌)하고, 안 된 건 원탭으로 정확한 설정화면으로 이동.
//   안드로이드 보안상 마지막 스위치는 사용자가 눌러야 함 → '감지 + 안내'가 최선. 돌아오면 1.5초마다 자동 재확인.
@Composable
fun AutoRecordSetupDialog(context: Context, onDone: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(1500); tick++ } }
    val refreshTrigger = tick  // tick 변화 시 재구성 → 아래 권한상태 재확인
    if (refreshTrigger < 0) return  // (사용 보장용, 실행 안 됨)

    val accOn = (Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services") ?: "").contains("com.callradar.app/com.callradar.app.NaviIntentReceiver")
    // [근본해결] 접근성이 켜지면 자동기록 토글을 자동으로 ON. "접근성만 켜고 토글 안 켜서 안 되는" 고질병 제거.
    //   (이 다이얼로그는 유저가 자동기록을 켜려고 열었을 때만 뜨므로, 접근성 켜지는 순간 켜주는 게 의도에 맞음)
    if (accOn) { try { context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit().putBoolean("auto_record_on", true).apply() } catch (e: Exception) {} }
    val overlayOn = try { Settings.canDrawOverlays(context) } catch (e: Exception) { false }
    val locOn = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    val batteryOn = try { (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(context.packageName) } catch (e: Exception) { true }
    val notifOn = try { androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName) } catch (e: Exception) { false }

    fun open(intent: Intent) { try { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {} }
    val pkgUri = android.net.Uri.parse("package:" + context.packageName)

    AlertDialog(
        onDismissRequest = onDone,
        confirmButton = { TextButton(onClick = onDone) { Text(if (accOn) "완료" else "닫기") } },
        title = { Text(if (accOn) "자동기록 설정 점검" else "자동기록을 켜려면", fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("아래를 켜면 자동기록이 완전히 작동해요. 안드로이드 보안상 마지막 스위치는 직접 눌러야 합니다. (돌아오면 자동으로 ✅ 표시)", fontSize = 12.sp, color = Color.Gray)
                Spacer(Modifier.height(12.dp))
                AutoSetupRow("① 접근성 (필수)", "택시앱 화면 읽어 자동기록", accOn) {
                    // [접근성 바로가기 수정] 전체 목록(ACTION_ACCESSIBILITY_SETTINGS)이 아니라 콜레이더 전용 페이지로 딥링크.
                    //   삼성 One UI 등에서 목록 깊이 묻혀 '바로가기가 안 되는' 문제 해결. 실패 시 전체 목록으로 폴백.
                    try {
                        val cn = android.content.ComponentName(context, com.callradar.app.NaviIntentReceiver::class.java).flattenToString()
                        val b = android.os.Bundle().apply { putString(":settings:fragment_args_key", cn) }
                        context.startActivity(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                            .putExtra(":settings:fragment_args_key", cn)
                            .putExtra(":settings:show_fragment_args", b)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                }
                // [v53 #103/#124] 삼성 '제한된 설정' — 원스토어/사이드로드 앱은 업데이트 후 접근성이 막혀 안 켜짐.
                //   앱 정보 ⋮ → '제한된 설정 허용'을 먼저 눌러야 ①접근성 스위치가 켜진다. (접근성 꺼져있을 때만 안내)
                if (android.os.Build.MANUFACTURER.contains("samsung", true) && !accOn) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text("🔒", fontSize = 18.sp)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("①-1 접근성이 안 켜지면: '제한된 설정 허용'", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE24B4A))
                            Text("앱 정보 우측 상단 ⋮ → '제한된 설정 허용' 누른 뒤 ①접근성을 켜세요 (삼성 업데이트 후 필수)", fontSize = 11.sp, color = Color.Gray)
                        }
                        TextButton(onClick = { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)) }) { Text("앱정보 열기") }
                    }
                }
                AutoSetupRow("② 화면 위 표시", "플로팅 배지·버튼", overlayOn) { open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)) }
                AutoSetupRow("③ 위치 (항상 허용)", "GPS 운행 자동기록", locOn) { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)) }
                AutoSetupRow("④ 배터리 최적화 제외", "백그라운드서 안 끊기게", batteryOn) { open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)) }
                // [삼성 전용] 표준 배터리 최적화 제외(④)로도 One UI의 '앱 잠자기/딥슬립'이 남아 접근성이 죽는다.
                //   앱 정보 > 배터리 > '제한 없음'을 직접 눌러야 완전 해결. (이 상태는 API로 감지 불가라 항상 안내)
                if (android.os.Build.MANUFACTURER.contains("samsung", true)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text("⚙️", fontSize = 18.sp)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("⑤ 삼성 필수: 배터리 '제한 없음'", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                            Text("열린 화면에서 '배터리' → '제한 없음' 선택", fontSize = 11.sp, color = Color.Gray)
                        }
                        TextButton(onClick = { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)) }) { Text("열기") }
                    }
                    /* ★★ [2026-12-02] **'절전 모드로 전환하지 않을 앱'은 ⑤와 다른 설정이다.**
                     *
                     *  ⑤(앱 정보 > 배터리 > 제한 없음)는 이미 안내하고 있었는데도 죽는다.
                     *  실측 60일: ACC_KILL 1,350건 / 78명. 되살아난 시각이 05~06시(102건)와
                     *  21시(49건)에 몰린다. 새벽 집중은 **밤새 재워뒀다 깨어나는** 모양이고,
                     *  그건 One UI 의 '잠자는 앱'이 하는 일이다. ⑤로는 안 막힌다.
                     *
                     *  이 설정은 API 로 상태를 읽을 수 없어 ✅ 표시를 못 한다. 그래서 항상 띄운다.
                     *  화면을 여는 인텐트도 기종·버전마다 달라서, 알려진 것들을 차례로 시도하고
                     *  다 실패하면 배터리 설정으로 보낸 뒤 경로를 글로 알려준다 —
                     *  **열리지 않는 버튼보다 읽을 수 있는 길 안내가 낫다.** */
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text("🌙", fontSize = 18.sp)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("⑥ 삼성 필수: '절전 모드로 전환하지 않을 앱'", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF59E0B))
                            Text("설정 → 배터리 → 백그라운드 사용 제한 → '절전 모드로 전환하지 않을 앱'에 콜레이더 추가. ⑤와 다른 설정이고, 이게 없으면 밤새 자동기록이 꺼집니다", fontSize = 11.sp, color = Color.Gray)
                        }
                        TextButton(onClick = {
                            val tries = listOf(
                                android.content.ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                                android.content.ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                                android.content.ComponentName("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                            )
                            var opened = false
                            for (cn in tries) {
                                try {
                                    context.startActivity(Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    opened = true; break
                                } catch (e: Exception) {}
                            }
                            if (!opened) open(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
                        }) { Text("열기") }
                    }
                }
                Spacer(Modifier.height(4.dp))
                AutoSetupRow("(선택) 알림 접근", "카드 결제금액 자동입력", notifOn) { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            }
        }
    )
}

@Composable
private fun AutoSetupRow(title: String, desc: String, granted: Boolean, onEnable: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(if (granted) "✅" else "⬜", fontSize = 18.sp)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
            Text(desc, fontSize = 11.sp, color = Color.Gray)
        }
        if (!granted) TextButton(onClick = onEnable) { Text("켜기") }
        else Text("완료", fontSize = 12.sp, color = Color(0xFF10B981))
    }
}
