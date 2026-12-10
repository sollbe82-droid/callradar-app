// ===== RecordsScreen v5 (2026-07-08) =====
// v7: 현금 별도집계(현금=기사 실수입, 카드/플랫폼과 분리 표시) + 운행추가 source=manual + 리셋버그(카드→card) 수정
// v5: 월별탭 정산 카드 추가 - 월매출/LPG지출(리터)/부가세환급 예상(환급률 설정시)
// v4: LPG 지출 리터(L) 입력 → 단가 자동곱 금액계산, 단가 prefs 저장
// v3: 자동 새로고침 - 화면복귀시 즉시갱신 + 운행기록탭 15초 백업
// v2: 제보탭 개편 - 왜 제보하나 설명 (실시간콜지도/AI핫존추천/정보원배지+포인트)
package com.callradar.app.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

private val SERVER_URL: String get() = Config.SERVER_URL

// [v22] 다이얼로그 키보드 가림 완전수정: AlertDialog는 별도 윈도우라 imePadding()이 IME inset을 못 받아 무시됨.
// 다이얼로그 윈도우에 decorFitsSystemWindows=false를 걸면 imePadding()이 실제 작동 → 저장 버튼이 키보드 위로 올라옴.
@Composable
private fun DialogImeFix() {
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(view) {
        var p: android.view.ViewParent? = view.parent
        var win: android.view.Window? = null
        while (p != null) {
            if (p is androidx.compose.ui.window.DialogWindowProvider) { win = p.window; break }
            p = p.parent
        }
        win?.let {
            // [금액 입력 시 화면 흔들림 수정]
            //  예전엔 ADJUST_RESIZE(창을 키보드만큼 줄임) + decorFitsSystemWindows=false + imePadding()을
            //  동시에 걸어서, 키보드 높이가 두 번 반영되며 다이얼로그가 위아래로 떨렸다(특히 삼성 기기).
            //  → 창 리사이즈는 끄고(ADJUST_NOTHING), 키보드 회피는 imePadding() 하나만 담당하게 한다.
            it.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(it, false)
        }
    }
}

// 운행/콜 공유 — 브랜딩 문구 + (등록된 오픈방이 있으면) 복사+방 열기 1터치, 없으면 공유시트
private fun shareTrip(context: android.content.Context, origin: String, dest: String, hour: String, minute: String, fare: String) {
    val prefs = context.getSharedPreferences("callradar_prefs", android.content.Context.MODE_PRIVATE)
    val room = (prefs.getString("share_room_url", "") ?: "").trim()
    val promo = (prefs.getString("share_promo", "") ?: "").trim()
    val time = if (hour.isNotEmpty()) hour.filter { it.isDigit() }.padStart(2, '0') + ":" + (minute.ifEmpty { "00" }).filter { it.isDigit() }.padStart(2, '0') + " " else ""
    val f = fare.filter { it.isDigit() }.toIntOrNull()
    val fareStr = if (f != null && f > 0) " · " + String.format("%,d", f) + "원" else ""
    // ★모든 공유문구에 브랜드 노출 (바이럴): 던지는 곳마다 콜레이더가 보임
    val brand = "\n\n📻 콜레이더 — 택시기사 수입관리·실시간 콜·공항정보" + (if (promo.isNotEmpty()) "\n$promo" else "")
    val text = "🚕 " + time + (origin.ifEmpty { "출발" }) + " → " + (dest.ifEmpty { "도착" }) + fareStr + brand
    if (room.isNotEmpty()) {
        // 1터치: 문구 자동복사 + 등록한 오픈방 바로 열기 (방에서 꾹→붙여넣기)
        try {
            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("콜레이더 공유", text))
        } catch (e: Exception) {}
        android.widget.Toast.makeText(context, "공유 문구 복사됨 — 방에서 꾹 눌러 붙여넣기 하세요", android.widget.Toast.LENGTH_LONG).show()
        try {
            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(room)).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "오픈방 주소가 올바르지 않아요 (설정에서 확인)", android.widget.Toast.LENGTH_SHORT).show()
        }
    } else {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, text)
        }
        context.startActivity(android.content.Intent.createChooser(intent, "공유하기").apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) })
    }
}

// [하루 기록 공유] 그날 운행(시간·출발→도착·플랫폼)을 이미지 카드로 공유.
//  includeAmount=false(기본): 금액 제외(기록만). true: 각 운행 금액 + 총매출 포함.
//  tripsChrono: 시간 오름차순(자정 넘김 포함, started_at 기준) 정렬된 목록.
private fun shareDayRecordsImage(context: android.content.Context, dateLabel: String, tripsChrono: List<TripRecord>, includeAmount: Boolean = false) {
    if (tripsChrono.isEmpty()) { android.widget.Toast.makeText(context, "공유할 운행 기록이 없어요", android.widget.Toast.LENGTH_SHORT).show(); return }
    try {
        val W = 1080
        val rowH = 96; val headerH = 300; val footerH = 150
        val H = headerH + tripsChrono.size * rowH + footerH
        val bmp = android.graphics.Bitmap.createBitmap(W, H, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        c.drawColor(android.graphics.Color.parseColor("#0E1524"))
        fun paint(sizePx: Float, colorHex: String, bold: Boolean = false, right: Boolean = false) = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor(colorHex); textSize = sizePx
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, if (bold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            textAlign = if (right) android.graphics.Paint.Align.RIGHT else android.graphics.Paint.Align.LEFT
        }
        val padL = 56f; val padR = (W - 56).toFloat()
        // [금액 포함 시] 금액을 오른쪽 끝, 플랫폼을 그 왼쪽으로 밀어 겹침 방지
        val fareX = padR; val platX = if (includeAmount) padR - 250f else padR
        // 헤더
        c.drawText("운행 기록", padL, 90f, paint(52f, "#F5F7FA", true))
        c.drawText("콜레이더", padR, 74f, paint(30f, "#8b97a8", false, true))
        c.drawText(dateLabel, padL, 148f, paint(34f, "#9aa6b6"))
        val first = tripsChrono.first().time; val last = tripsChrono.last().time
        val range = if (first.isNotEmpty() && last.isNotEmpty()) "  ·  $first~$last" else ""
        /* ★★ [2026-11-22] 매출 합계에서 **통행료가 빠져 있었다.**
         *  11/15 대표 결정 — "이거 미터기 전표잖아. 이거는 다 매출로 들어가 있어야 돼.
         *  그래야지 차이가 안 생기지." 서버(stats/daily, today)는 그 규칙대로 더하는데
         *  화면이 직접 세는 이 다섯 자리만 옛 방식이었다.
         *  실측 11/22: 서버 545,300원 / 화면 526,000원. 차이 19,300원 = 그날 통행료 합계.
         *  홈은 서버 값을 받아 쓰니 맞고 기록 화면만 틀려서, 두 화면이 매일 어긋났다. */
        val total = tripsChrono.sumOf { it.fare + it.promo + it.toll /* 팁은 별개 소득(2026-08-23 결정) — 서버 합계와 맞춘다 */ }
        val cntLabel = "총 ${tripsChrono.size}건$range" + if (includeAmount) "  ·  ${String.format("%,d", total)}원" else ""
        c.drawText(cntLabel, padL, 210f, paint(40f, "#5DCAA5", true))
        // 컬럼 헤더 + 구분선
        val colY = 262f
        c.drawText("시간", padL, colY, paint(26f, "#8b97a8"))
        c.drawText("출발 → 도착", padL + 150f, colY, paint(26f, "#8b97a8"))
        c.drawText("플랫폼", platX, colY, paint(26f, "#8b97a8", false, true))
        if (includeAmount) c.drawText("금액", fareX, colY, paint(26f, "#8b97a8", false, true))
        val line = android.graphics.Paint().apply { color = android.graphics.Color.parseColor("#26324a"); strokeWidth = 1.5f }
        c.drawLine(padL, colY + 20f, padR, colY + 20f, line)
        // 행
        var y = (headerH + 60).toFloat()
        val cut = { s: String, n: Int -> if (s.length > n) s.take(n) + "…" else s }
        for (t in tripsChrono) {
            c.drawText(if (t.time.isNotEmpty()) t.time else "-", padL, y, paint(30f, "#c3ccd8"))
            val route = (if (t.origin.isNotEmpty()) cut(t.origin, 7) + " → " else "") + cut(t.destination.ifEmpty { "도착" }, if (includeAmount) 9 else 12)
            c.drawText(route, padL + 150f, y, paint(32f, "#E5E7EB"))
            c.drawText(cut(t.platform, 6), platX, y, paint(27f, "#9aa6b6", false, true))
            if (includeAmount) c.drawText(if (t.fare > 0) String.format("%,d", t.fare) else "-", fareX, y, paint(30f, "#E5E7EB", true, true))
            y += rowH
            c.drawLine(padL, y - 40f, padR, y - 40f, android.graphics.Paint().apply { color = android.graphics.Color.parseColor("#1b2436"); strokeWidth = 1f })
        }
        // 푸터 브랜드
        c.drawText("콜레이더 — 택시기사 수입관리 · 실시간 콜 · 공항정보", (W / 2).toFloat(), (H - 60).toFloat(),
            paint(26f, "#7d8899").apply { textAlign = android.graphics.Paint.Align.CENTER })
        // 저장 + 공유
        val dir = java.io.File(context.cacheDir, "shares").apply { mkdirs() }
        val f = java.io.File(dir, "day_records_${System.currentTimeMillis()}.png")
        java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "image/png"; putExtra(android.content.Intent.EXTRA_STREAM, uri); addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(android.content.Intent.createChooser(intent, "하루 기록 공유").apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) })
    } catch (e: Exception) { android.widget.Toast.makeText(context, "공유 이미지 생성 실패", android.widget.Toast.LENGTH_SHORT).show() }
}

data class TripRecord(val id: Int, val origin: String, val destination: String, val fare: Int, val platform: String, val time: String, val date: String, val paymentType: String = "auto", val endTime: String = "", val rawDate: String = "", val tip: Int = 0, val promo: Int = 0, val promoType: String = "", val startMs: Long = 0L, val endMs: Long = 0L, val toll: Int = 0)
/** [2026-12-03] 퀘스트 등 운행이 아닌 수입. 매출엔 들어가고 운행 건수·평균엔 안 들어간다. */
data class ExtraRecord(val id: Int, val title: String, val amount: Int, val time: String, val date: String, val platform: String, val source: String)
data class DailyRecord(val date: String, val tripCount: Int, val totalFare: Int, val cardFare: Int = 0, val cashFare: Int = 0, val expense: Int = 0)
/* [대표 제보 2026-11-17] "4일 지출을 적었는데 17일로 저장됐고, 4일로 바꿔 저장해도 안 바뀐다."
 *   ① 수정 화면을 열 때 날짜를 원본에서 채우지 않았다 → 직전에 쓰던 값(오늘)이 남았다.
 *   ② 저장할 때 expense_date 를 아예 안 보냈다("날짜는 유지"라고 주석까지 달려 있었다).
 *  date 는 "11/04 (수)" 처럼 보여주려고 만든 문자열이라 되돌려 쓸 수 없다 → isoDate 를 따로 든다. */
data class ExpenseRecord(val id: Int, val category: String, val amount: Int, val expenseType: String, val memo: String, val date: String, val liters: Double = 0.0, val isoDate: String = "")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordsScreen(userId: String, onOpenDailySettlement: () -> Unit = {}, onOpenSettings: () -> Unit = {}, embedded: Boolean = false) {   // embedded=간편모드 SimpleWrap 안 (상단 여백 축소)
    val bg = AppTheme.bg; val card = AppTheme.card; val accent = Color(0xFFF59E0B); val green = Color(0xFF10B981); val red = Color(0xFFEF4444); val muted = Color(0xFF6B7280)
    var selectedTab by remember { mutableStateOf(0) }
    var trips by remember { mutableStateOf<List<TripRecord>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var dateFilter by remember { mutableStateOf("오늘") }
    var customDate by remember { mutableStateOf("") }
    var showDatePicker by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }
    var showEditDatePicker by remember { mutableStateOf(false) }  // [v18] 편집 날짜 지정
    var editingTrip by remember { mutableStateOf<TripRecord?>(null) }
    var editDest by remember { mutableStateOf("") }
    var editOrigin by remember { mutableStateOf("") }
    var editFare by remember { mutableStateOf("") }
    var editTip by remember { mutableStateOf("") }
    var editToll by remember { mutableStateOf("") }   // [통행료] 서버가 궤적으로 자동 감지하지만, 기사가 고치면 그 값이 우선
    var editPromo by remember { mutableStateOf("") }
    var editPromoType by remember { mutableStateOf("프로모션") }
    var editHour by remember { mutableStateOf("") }
    var editDate by remember { mutableStateOf("") }  // [v6] 수정 시 원래 트립 날짜 유지
    var editMinute by remember { mutableStateOf("") }
    var editPaymentType by remember { mutableStateOf("auto") }
    var editPlatform by remember { mutableStateOf("") }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showQuickFare by remember { mutableStateOf(false) }
    var quickFareTrip by remember { mutableStateOf<TripRecord?>(null) }
    var quickFareInput by remember { mutableStateOf("") }
    var quickFarePlatform by remember { mutableStateOf("") }  // [v18] 금액 입력 시 플랫폼 지정
    var deletingTrip by remember { mutableStateOf<TripRecord?>(null) }
    var extras by remember { mutableStateOf<List<ExtraRecord>>(emptyList()) }       // [2026-12-03] 퀘스트
    var deletingExtra by remember { mutableStateOf<ExtraRecord?>(null) }
    var showAddQuest by remember { mutableStateOf(false) }
    var showManualDialog by remember { mutableStateOf(false) }
    var isReportMode by remember { mutableStateOf(false) }
    // [v6] 추가/지출 다이얼로그에서 쓸 날짜 (기본=오늘, 지난 날 기록 입력 가능)
    val todayStr = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())
    }
    var manualDate by remember { mutableStateOf(todayStr) }
    var expenseDate by remember { mutableStateOf(todayStr) }
    var showManualDatePicker by remember { mutableStateOf(false) }
    var showExpenseDatePicker by remember { mutableStateOf(false) }
    var manualOrigin by remember { mutableStateOf("") }
    var manualDest by remember { mutableStateOf("") }
    var manualFare by remember { mutableStateOf("") }
    var manualTip by remember { mutableStateOf("") }
    var manualPromo by remember { mutableStateOf("") }
    var manualPromoType by remember { mutableStateOf("프로모션") }
    var manualHour by remember { mutableStateOf("") }
    var manualPlatform by remember { mutableStateOf("길빵/예약") }
    var manualMinute by remember { mutableStateOf("") }
    var manualPaymentType by remember { mutableStateOf("카드") }
    var expenses by remember { mutableStateOf<List<ExpenseRecord>>(emptyList()) }
    var showExpenseDialog by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val expensePrefs = ctx.getSharedPreferences("callradar_prefs", android.content.Context.MODE_PRIVATE)
    val dayStartHour = expensePrefs.getInt("day_start_hour", 0)   // [v19] 영업일 시작(야간·일차 기사)
    // [유저제안] 기사 설정의 연료 종류(fuel_type)를 기본값으로 쓴다.
    //  전기차 기사에게 매번 'LPG'가 먼저 뜨는 건 말이 안 된다. 차는 하나고 잘 안 바뀐다.
    //  (설정: 더보기 → 기사 설정 → 가스·연료 → LPG / ⚡전기차)
    val myFuel = expensePrefs.getString("fuel_type", "lpg") ?: "lpg"
    var expenseCategory by remember { mutableStateOf(if (myFuel == "ev") "전기" else "LPG") }
    var expenseAmount by remember { mutableStateOf("") }
    var expenseLiters by remember { mutableStateOf("") }
    var lpgPrice by remember { mutableStateOf(expensePrefs.getInt("lpg_price", 1050).toString()) }
    // [2026-08-29 대표 지시] 리터당 할인은 지출 입력에서 빼고 **월 요약표**로 옮긴다.
    //  `리터당 할인액 × 월 총사용리터 = 총할인액`
    //
    //  ★ 새 키다. 옛 `lpg_discount` 를 재사용하면 안 된다 —
    //    과거 연료 지출은 `리터 × (단가 − 할인)` 으로 **이미 깎인 금액**이 저장돼 있어서,
    //    같은 값을 월 합계에서 또 빼면 그 달들이 이중차감된다.
    //    새 키는 0 으로 시작하므로 기존 기사는 화면이 그대로고, 넣는 순간부터 맞는다.
    var showLpgSheet2 by remember { mutableStateOf(false) }
    var expenseType by remember { mutableStateOf("business") }
    var expenseTaxDeductible by remember { mutableStateOf(true) }   // [v32] 세금적용(경비 인정) 여부
    var expenseMemo by remember { mutableStateOf("") }
    var showDeleteExpense by remember { mutableStateOf(false) }
    var deletingExpense by remember { mutableStateOf<ExpenseRecord?>(null) }
    var editingExpenseId by remember { mutableStateOf<Int?>(null) }   // [지출수정] null=추가, 값=그 id 수정
    val scope = rememberCoroutineScope()

    val focusManager = LocalFocusManager.current
    val teleCtx = androidx.compose.ui.platform.LocalContext.current
    fun getFilterDate(): String? {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA); sdf.timeZone = TimeZone.getTimeZone("Asia/Seoul")
        // [v22] 홈 /api/today와 동일한 영업일 경계 사용: now에서 dayStart시간을 빼 현재 영업일을 구함(야간기사 홈-기록 "오늘" 불일치 해소)
        return when (dateFilter) {
            "오늘" -> { val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")); cal.add(Calendar.HOUR_OF_DAY, -dayStartHour); sdf.format(cal.time) }
            "어제" -> { val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")); cal.add(Calendar.HOUR_OF_DAY, -dayStartHour); cal.add(Calendar.DAY_OF_MONTH, -1); sdf.format(cal.time) }
            "날짜선택" -> customDate.ifEmpty { null }
            else -> null
        }
    }

    // [UI춤 버그] showSpinner=false면 전체 스피너 없이 조용히 목록만 교체(수정/삭제 후 화면이 깜빡·튀는 것 방지).
    fun loadData(showSpinner: Boolean = true) {
        scope.launch {
            try {
                if (showSpinner) isLoading = true; val filterDate = getFilterDate()
                val url = if (filterDate != null) "$SERVER_URL/api/trips/$userId?date=$filterDate&limit=100&dayStart=$dayStartHour" else "$SERVER_URL/api/trips/$userId?limit=100"
                val tripsResponse = withContext(Dispatchers.IO) { val conn = (URL(url).openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }; conn.inputStream.bufferedReader().readText() }
                val tripsJson = JSONArray(tripsResponse); val tripList = mutableListOf<TripRecord>()
                for (i in 0 until tripsJson.length()) {
                    val obj = tripsJson.getJSONObject(i); val rawTime = obj.optString("started_at", "")
                    val formattedTime = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val date = sdf.parse(rawTime); val out = SimpleDateFormat("HH:mm", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(date!!) } catch (e: Exception) { "" }
                    val formattedDate = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val date = sdf.parse(rawTime); val out = SimpleDateFormat("MM/dd (E)", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(date!!) } catch (e: Exception) { "" }
                    val rawDateStr = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val date = sdf.parse(rawTime); val out = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(date!!) } catch (e: Exception) { "" }
                    val rawEndTime = obj.optString("ended_at", "")
                    val formattedEndTime = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val date = sdf.parse(rawEndTime); val out = SimpleDateFormat("HH:mm", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(date!!) } catch (e: Exception) { "" }
                    // [삭제정합] 삭제 시 궤적 실차 구간을 되돌리기 위해 epoch(ms)도 보관
                    val startMsV = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); sdf.parse(rawTime)?.time ?: 0L } catch (e: Exception) { 0L }
                    val endMsV = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); sdf.parse(rawEndTime)?.time ?: 0L } catch (e: Exception) { 0L }
                    tripList.add(TripRecord(obj.optInt("id", 0), obj.optString("origin", ""), obj.optString("destination", "목적지 없음"), obj.optInt("fare", 0), obj.optString("platform", ""), formattedTime, formattedDate, obj.optString("payment_type", "auto"), formattedEndTime, rawDateStr, obj.optInt("tip", 0), obj.optInt("promo", 0), obj.optString("promo_type", ""), startMsV, endMsV, obj.optInt("toll", 0)))
                }
                trips = tripList
                /* [2026-12-03] 퀘스트(운행 아님)를 같은 날짜로 불러온다. 실패해도 운행 목록은 그대로 보인다. */
                extras = try {
                    val xu = if (filterDate != null) "$SERVER_URL/api/extra-income/$userId?date=$filterDate" else "$SERVER_URL/api/extra-income/$userId"
                    val xr = withContext(Dispatchers.IO) { (URL(xu).openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 20000 }.inputStream.bufferedReader().readText() }
                    val xa = JSONArray(xr)
                    (0 until xa.length()).map { i -> val o = xa.getJSONObject(i)
                        ExtraRecord(o.optInt("id"), o.optString("title", "퀘스트"), o.optInt("amount"), o.optString("time"), o.optString("date"), o.optString("platform", "우버"), o.optString("source")) }
                } catch (e: Exception) { emptyList() }
                isLoading = false
            } catch (e: Exception) { isLoading = false }
        }
    }

    // [성능 2026-08-28] LaunchedEffect(Unit) 이 있었는데, 아래 것도 최초 조립에서 실행되므로
    //  진입할 때마다 /api/trips 를 두 번 불렀다(스피너도 두 번 깜빡였다). 위 줄을 지운다.
    LaunchedEffect(dateFilter, customDate) { loadData() }

    // [v6] 입력 중에는 자동 갱신 금지
    // 기존: ON_RESUME + 15초 주기로 무조건 loadData() → 기록 추가/수정 중 화면이 초기화돼 입력이 날아감
    // 변경: 다이얼로그가 하나라도 열려 있으면 갱신을 건너뛰고, 15초 폴링은 제거
    //       (실시간 갱신이 필요한 건 공항 탭이지 기록 탭이 아님)
    val isAnyDialogOpen = showManualDialog || showExpenseDialog || showEditDialog ||
        showQuickFare || showDeleteConfirm || showDatePicker

    val recLifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(recLifecycleOwner, isAnyDialogOpen) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && !isAnyDialogOpen) { loadData() }
        }
        recLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { recLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // DatePicker
    if (showDatePicker) {
        val datePickerState = rememberDatePickerState()
        DatePickerDialog(onDismissRequest = { showDatePicker = false },
            confirmButton = { Button(onClick = { datePickerState.selectedDateMillis?.let { millis -> val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA); sdf.timeZone = TimeZone.getTimeZone("Asia/Seoul"); customDate = sdf.format(Date(millis)); dateFilter = "날짜선택" }; showDatePicker = false }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("선택", color = Color.Black) } },
            dismissButton = { OutlinedButton(onClick = { showDatePicker = false }) { Text("취소") } },
            colors = DatePickerDefaults.colors(containerColor = AppTheme.card)
        ) { DatePicker(state = datePickerState) }
    }

    // [v6] 운행 추가용 날짜 선택
    if (showManualDatePicker) {
        val st = rememberDatePickerState()
        DatePickerDialog(onDismissRequest = { showManualDatePicker = false },
            confirmButton = { Button(onClick = {
                st.selectedDateMillis?.let { millis ->
                    val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                    sdf.timeZone = TimeZone.getTimeZone("Asia/Seoul")
                    manualDate = sdf.format(Date(millis))
                }; showManualDatePicker = false
            }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("선택", color = Color.Black) } },
            dismissButton = { OutlinedButton(onClick = { showManualDatePicker = false }) { Text("취소") } },
            colors = DatePickerDefaults.colors(containerColor = AppTheme.card)
        ) { DatePicker(state = st) }
    }

    // [v18] 운행 수정용 날짜 선택
    if (showEditDatePicker) {
        val st = rememberDatePickerState()
        DatePickerDialog(onDismissRequest = { showEditDatePicker = false },
            confirmButton = { Button(onClick = {
                st.selectedDateMillis?.let { millis ->
                    val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                    sdf.timeZone = TimeZone.getTimeZone("Asia/Seoul")
                    editDate = sdf.format(Date(millis))
                }; showEditDatePicker = false
            }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("선택", color = Color.Black) } },
            dismissButton = { OutlinedButton(onClick = { showEditDatePicker = false }) { Text("취소") } },
            colors = DatePickerDefaults.colors(containerColor = AppTheme.card)
        ) { DatePicker(state = st) }
    }

    // [v6] 지출 추가용 날짜 선택
    if (showExpenseDatePicker) {
        val st = rememberDatePickerState()
        DatePickerDialog(onDismissRequest = { showExpenseDatePicker = false },
            confirmButton = { Button(onClick = {
                st.selectedDateMillis?.let { millis ->
                    val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                    sdf.timeZone = TimeZone.getTimeZone("Asia/Seoul")
                    expenseDate = sdf.format(Date(millis))
                }; showExpenseDatePicker = false
            }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("선택", color = Color.Black) } },
            dismissButton = { OutlinedButton(onClick = { showExpenseDatePicker = false }) { Text("취소") } },
            colors = DatePickerDefaults.colors(containerColor = AppTheme.card)
        ) { DatePicker(state = st) }
    }

    // 수정 다이얼로그
    if (showEditDialog && editingTrip != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { showEditDialog = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            DialogImeFix()
            BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              val scrollMaxH = (maxHeight - 150.dp).coerceIn(140.dp, 440.dp)
              Surface(shape = RoundedCornerShape(20.dp), color = AppTheme.card, modifier = Modifier.fillMaxWidth(0.94f)) {
              Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("운행 기록 수정", color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Column(modifier = Modifier.heightIn(max = scrollMaxH).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("시간 수정", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                // [v18] 날짜 지정
                Text("날짜", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                OutlinedButton(onClick = { showEditDatePicker = true }, modifier = Modifier.fillMaxWidth(), border = androidx.compose.foundation.BorderStroke(1.dp, if (editDate != todayStr) accent else Color(0xFF374151))) {
                    Text(if (editDate == todayStr) "$editDate (오늘)" else editDate.ifEmpty { "날짜 선택" }, color = if (editDate != todayStr) accent else AppTheme.text, fontSize = 14.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(value = editHour, onValueChange = { v -> val f = v.filter { it.isDigit() }.take(2); if (f.isEmpty() || f.toInt() <= 23) editHour = f }, label = { Text("시", color = muted) }, modifier = Modifier.width(72.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    Text(":", color = AppTheme.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(value = editMinute, onValueChange = { v -> val f = v.filter { it.isDigit() }.take(2); if (f.isEmpty() || f.toInt() <= 59) editMinute = f }, label = { Text("분", color = muted) }, modifier = Modifier.width(72.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                }
                OutlinedTextField(value = editOrigin, onValueChange = { editOrigin = it }, label = { Text("출발지", color = muted) }, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                OutlinedTextField(value = editDest, onValueChange = { editDest = it }, label = { Text("목적지", color = muted) }, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                OutlinedTextField(value = editFare, onValueChange = { editFare = it.filter { c -> c.isDigit() } }, label = { Text("금액 (원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                Text("결제 방식", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("카드" to "card", "현금" to "cash", "자동결제" to "auto").forEach { (label, value) -> FilterChip(selected = editPaymentType == value, onClick = { editPaymentType = value }, label = { Text(label, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
                Text("플랫폼", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("카카오T", "우버", "티머니고", "길빵/예약").forEach { p -> FilterChip(selected = editPlatform == p, onClick = { editPlatform = p }, label = { Text(p, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
                // [v23] 추가금·팁 (비워두면 기존값 유지). 수동추가와 동일
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { Text("추가금", fontSize = 13.sp, color = Color(0xFF9CA3AF)); listOf("프로모션", "포인트콜", "팁").forEach { t -> FilterChip(selected = editPromoType == t, onClick = { editPromoType = t }, label = { Text(t, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
                OutlinedTextField(value = editPromo, onValueChange = { editPromo = it.filter { c -> c.isDigit() } }, label = { Text("추가금 (선택, 원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                OutlinedTextField(value = editTip, onValueChange = { editTip = it.filter { c -> c.isDigit() } }, label = { Text("팁 (선택, 원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Color(0xFFFBBF24), unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                // [통행료] 요금소를 지나면 서버가 궤적으로 자동으로 채운다. 금액이 다르면 여기서 고친다.
                OutlinedTextField(value = editToll, onValueChange = { editToll = it.filter { c -> c.isDigit() } }, label = { Text("통행료 (선택, 원)", color = muted) }, supportingText = { Text("결제화면이 읽히면 자동으로 채워집니다 · 비었으면 직접 입력", fontSize = 11.sp, color = Color(0xFF6B7280)) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Color(0xFF60A5FA), unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { shareTrip(ctx, editOrigin, editDest, editHour, editMinute, editFare) }, contentPadding = PaddingValues(horizontal = 10.dp), shape = RoundedCornerShape(10.dp)) { Text("🔗 공유", color = accent, fontSize = 13.sp) }
                    OutlinedButton(onClick = { showEditDialog = false }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) { Text("취소") }
                    Button(onClick = { scope.launch { try { withContext(Dispatchers.IO) { val json = JSONObject().apply { put("user_id", userId); if (editDest.isNotEmpty()) put("destination", editDest); if (editOrigin.isNotEmpty()) put("origin", editOrigin); if (editFare.isNotEmpty()) put("fare", (editFare.filter { it.isDigit() }.toIntOrNull() ?: 0)); put("payment_type", editPaymentType); if (editPlatform.isNotEmpty()) put("platform", editPlatform); if (editPromo.isNotEmpty()) { put("promo", editPromo.toIntOrNull() ?: 0); put("promo_type", editPromoType) }; if (editTip.isNotEmpty()) put("tip", editTip.toIntOrNull() ?: 0); if (editToll.isNotEmpty()) { put("toll", editToll.toIntOrNull() ?: 0); put("toll_src", "manual") }; if (editHour.isNotEmpty() && editMinute.isNotEmpty()) { try { val today = editDate; val h = editHour.filter { it.isDigit() }.padStart(2, '0'); val m = editMinute.filter { it.isDigit() }.padStart(2, '0'); val fullSdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()); fullSdf.timeZone = TimeZone.getTimeZone("Asia/Seoul"); val kstDate = fullSdf.parse("${today}T${h}:${m}:00"); val utcSdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); utcSdf.timeZone = TimeZone.getTimeZone("UTC"); put("started_at", utcSdf.format(kstDate!!)) } catch (e: Exception) {} } }; val conn = (URL("$SERVER_URL/api/trips/${editingTrip!!.id}").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }; conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.flush() }; conn.responseCode in 200..299 }.let { ok -> if (ok) { showEditDialog = false; kotlinx.coroutines.delay(500); loadData(false) } else { android.widget.Toast.makeText(ctx, "수정 실패 · 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show() } } } catch (e: Exception) { android.widget.Toast.makeText(ctx, "수정 실패 · 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show() } } }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp), colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = Color.Black, fontWeight = FontWeight.Bold) }
                }
              }
              }
            }
        }
    }

    // 빠른 금액 입력
    if (showQuickFare && quickFareTrip != null) {
        AlertDialog(onDismissRequest = { showQuickFare = false },
            title = { Text("금액 입력", color = AppTheme.text, fontWeight = FontWeight.Bold) },
            text = { Column {
                Text("${quickFareTrip!!.destination}", fontSize = 14.sp, color = AppTheme.text, modifier = Modifier.padding(bottom = 8.dp))
                OutlinedTextField(value = quickFareInput, onValueChange = { quickFareInput = it.filter { c -> c.isDigit() } }, label = { Text("금액 (원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) { listOf(5000, 10000, 15000, 30000, 50000).forEach { amount -> OutlinedButton(onClick = { quickFareInput = amount.toString() }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text("${amount/1000}천", fontSize = 11.sp) } } }
                // [v18] 플랫폼 지정 (금액 입력 시 함께)
                Spacer(Modifier.height(8.dp))
                Text("플랫폼", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("카카오T", "우버", "티머니고", "길빵/예약").forEach { p -> FilterChip(selected = quickFarePlatform == p, onClick = { quickFarePlatform = p }, label = { Text(p, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = Color(0xFF9CA3AF))) } }
            } },
            confirmButton = { Button(onClick = { val f = quickFareInput.toIntOrNull(); if (f != null && f > 0) { val platSel = quickFarePlatform; scope.launch { try { withContext(Dispatchers.IO) { val json = JSONObject().apply { put("user_id", userId); put("fare", f); if (platSel.isNotEmpty()) put("platform", platSel) }; val conn = (URL("$SERVER_URL/api/trips/${quickFareTrip!!.id}").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }; conn.outputStream.write(json.toString().toByteArray(Charsets.UTF_8)); conn.responseCode in 200..299 }.let { ok -> if (ok) loadData(false) else android.widget.Toast.makeText(ctx, "저장 실패 · 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show() } } catch (e: Exception) { android.widget.Toast.makeText(ctx, "저장 실패 · 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show() } } }; quickFarePlatform = ""; showQuickFare = false }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = Color.Black) } },
            dismissButton = { OutlinedButton(onClick = { quickFarePlatform = ""; showQuickFare = false }) { Text("취소") } }, containerColor = AppTheme.card)
    }

    // 삭제 확인
    // [2026-12-03] 퀘스트 삭제 확인
    deletingExtra?.let { x ->
        AlertDialog(onDismissRequest = { deletingExtra = null },
            title = { Text("퀘스트 삭제", color = AppTheme.text) },
            text = { Text("${x.date} ${x.time}  ${x.title}  +${String.format("%,d", x.amount)}원\n이 퀘스트 기록을 삭제합니다.", color = Color(0xFF9CA3AF), fontSize = 13.sp) },
            confirmButton = { Button(onClick = {
                val id = x.id; deletingExtra = null
                scope.launch { try { withContext(Dispatchers.IO) { (URL("$SERVER_URL/api/extra-income/$id").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "DELETE"; connectTimeout = 8000; readTimeout = 15000 }.responseCode } } catch (e: Exception) {}; loadData(false) }
            }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))) { Text("삭제", color = Color.White) } },
            dismissButton = { TextButton(onClick = { deletingExtra = null }) { Text("취소", color = Color(0xFF9CA3AF)) } },
            containerColor = AppTheme.card)
    }
    // [2026-12-03] 퀘스트 직접 추가 — 화면 인식을 못 했거나 카카오 등 다른 플랫폼 보상
    if (showAddQuest) {
        var qAmt by remember { mutableStateOf("") }
        var qTitle by remember { mutableStateOf("퀘스트") }
        var qPlat by remember { mutableStateOf("우버") }
        var qTime by remember { mutableStateOf(SimpleDateFormat("HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())) }
        AlertDialog(onDismissRequest = { showAddQuest = false },
            title = { Text("🏆 퀘스트 추가 (${getFilterDate() ?: ""})", color = AppTheme.text) },
            text = { Column {
                OutlinedTextField(value = qAmt, onValueChange = { qAmt = it.filter { c -> c.isDigit() }.take(7) }, label = { Text("금액(원)") }, singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                OutlinedTextField(value = qTitle, onValueChange = { qTitle = it.take(30) }, label = { Text("이름") }, singleLine = true)
                OutlinedTextField(value = qTime, onValueChange = { qTime = it.take(5) }, label = { Text("시각(HH:mm)") }, singleLine = true)
                Row { listOf("우버", "카카오T", "기타").forEach { pl -> FilterChip(selected = qPlat == pl, onClick = { qPlat = pl }, label = { Text(pl) }, modifier = Modifier.padding(end = 6.dp)) } }
            } },
            confirmButton = { Button(onClick = {
                val amt = qAmt.toIntOrNull() ?: 0; val d = getFilterDate()
                if (amt >= 100 && d != null && Regex("^\\d{2}:\\d{2}$").matches(qTime)) {
                    showAddQuest = false
                    scope.launch { try { withContext(Dispatchers.IO) {
                        val c = (URL("$SERVER_URL/api/extra-income").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                        c.outputStream.write(JSONObject().apply { put("date", d); put("time", qTime); put("amount", amt); put("title", qTitle.ifBlank { "퀘스트" }); put("platform", qPlat) }.toString().toByteArray()); c.responseCode } } catch (e: Exception) {}; loadData(false) }
                }
            }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("추가", color = Color.Black) } },
            dismissButton = { TextButton(onClick = { showAddQuest = false }) { Text("취소", color = Color(0xFF9CA3AF)) } },
            containerColor = AppTheme.card)
    }
    if (showDeleteConfirm && deletingTrip != null) {
        AlertDialog(onDismissRequest = { showDeleteConfirm = false },
            title = { Text("삭제", color = AppTheme.text, fontWeight = FontWeight.Bold) },
            /* ★★ [2026-11-19] 여태 "이 운행 기록을" 이라고만 했다. 어느 건인지 안 보여줬다.
             *  목록이 길면 휴지통을 누른 줄과 다이얼로그가 가리키는 줄이 같은지 확인할 방법이 없다.
             *  실제로 유령 2건을 지우다 **아래 건이 먼저 지워졌다**. 둘 다 지울 거라 넘어갔지만,
             *  한 건만 지우려던 거였으면 매출이 사라진다. 무엇을 지우는지 적는다. */
            text = { Column {
                Text("${deletingTrip!!.origin} → ${deletingTrip!!.destination}", color = AppTheme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text("${deletingTrip!!.platform} · ${deletingTrip!!.date} · ${deletingTrip!!.time}" +
                     (if (deletingTrip!!.endTime.isNotBlank()) "~${deletingTrip!!.endTime}" else ""),
                     color = Color(0xFF9CA3AF), fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Text(if (deletingTrip!!.fare > 0) String.format("%,d원", deletingTrip!!.fare) else "금액 미입력",
                     color = if (deletingTrip!!.fare > 0) Color(0xFF10B981) else Color(0xFF9CA3AF),
                     fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Text("이 운행 기록을 삭제합니다. 되돌릴 수 없습니다.", color = Color(0xFF9CA3AF), fontSize = 13.sp)
            } },
            confirmButton = { Button(onClick = { val trip = deletingTrip!!; scope.launch { try { withContext(Dispatchers.IO) { val json = JSONObject().apply { put("user_id", userId) }; val conn = (URL("$SERVER_URL/api/trips/${trip.id}").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "DELETE"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }; conn.outputStream.write(json.toString().toByteArray()); conn.responseCode in 200..299 }.let { ok -> if (ok) { // [삭제정합] 삭제한 운행 시간대의 로컬 궤적을 공차로 되돌림(실차율·실차시간 요약 잔존 방지)
                if (trip.startMs > 0L) { val endW = if (trip.endMs > trip.startMs) trip.endMs else trip.startMs + 40 * 60_000L; try { com.callradar.app.LocalTrackDatabase.getInstance(ctx).markVacant(trip.startMs - 60_000L, endW + 60_000L) } catch (e: Exception) {} }
                loadData(false) } else android.widget.Toast.makeText(ctx, "삭제 실패 · 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show() } } catch (e: Exception) { android.widget.Toast.makeText(ctx, "삭제 실패 · 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show() } }; showDeleteConfirm = false }, colors = ButtonDefaults.buttonColors(containerColor = red)) { Text("삭제", color = AppTheme.text) } },
            dismissButton = { OutlinedButton(onClick = { showDeleteConfirm = false }) { Text("취소") } }, containerColor = AppTheme.card)
    }

    // 직접추가
    if (showManualDialog) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { showManualDialog = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            DialogImeFix()
            BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              val scrollMaxH = (maxHeight - 150.dp).coerceIn(140.dp, 440.dp)
              Surface(shape = RoundedCornerShape(20.dp), color = AppTheme.card, modifier = Modifier.fillMaxWidth(0.94f)) {
              Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (isReportMode) "콜 제보" else "운행 추가", color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Column(modifier = Modifier.heightIn(max = scrollMaxH).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // [v6] 날짜 선택 - 지난 날 운행도 입력 가능 (기본=오늘)
                if (!isReportMode) {
                    Text("날짜", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                    OutlinedButton(onClick = { showManualDatePicker = true }, modifier = Modifier.fillMaxWidth(),
                        border = androidx.compose.foundation.BorderStroke(1.dp, if (manualDate != todayStr) accent else Color(0xFF374151))) {
                        Text(if (manualDate == todayStr) "$manualDate (오늘)" else manualDate,
                            color = if (manualDate != todayStr) accent else AppTheme.text, fontSize = 14.sp)
                    }
                }
                Text("플랫폼", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("카카오T", "우버", "티머니고", "길빵/예약").forEach { p -> FilterChip(selected = manualPlatform == p, onClick = { manualPlatform = p }, label = { Text(p, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
                if (!isReportMode) {
                    Text("결제 방식", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("카드" to "card", "현금" to "cash", "자동결제" to "auto").forEach { (label, value) -> FilterChip(selected = manualPaymentType == value, onClick = { manualPaymentType = value }, label = { Text(label, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
                }
                Spacer(Modifier.height(8.dp))
                Text("시간", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(value = manualHour, onValueChange = { v -> val f = v.filter { it.isDigit() }.take(2); if (f.isEmpty() || f.toInt() <= 23) manualHour = f }, label = { Text("시", color = muted) }, modifier = Modifier.width(72.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    Text(":", color = AppTheme.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(value = manualMinute, onValueChange = { v -> val f = v.filter { it.isDigit() }.take(2); if (f.isEmpty() || f.toInt() <= 59) manualMinute = f }, label = { Text("분", color = muted) }, modifier = Modifier.width(72.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    OutlinedButton(onClick = { val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")); manualHour = cal.get(Calendar.HOUR_OF_DAY).toString().padStart(2, '0'); manualMinute = cal.get(Calendar.MINUTE).toString().padStart(2, '0') }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text("지금", fontSize = 12.sp) }
                }
                OutlinedTextField(value = manualOrigin, onValueChange = { manualOrigin = it }, label = { Text("출발지", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                OutlinedTextField(value = manualDest, onValueChange = { manualDest = it }, label = { Text("목적지", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                OutlinedTextField(value = manualFare, onValueChange = { manualFare = it.filter { c -> c.isDigit() } }, label = { Text("금액 (원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                // [v10] 팁(⑭) — 선택 입력
                OutlinedTextField(value = manualTip, onValueChange = { manualTip = it.filter { c -> c.isDigit() } }, label = { Text("팁 (선택, 원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Color(0xFFFBBF24), unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                // [v10] 현금 입력 간편화 — 원터치 금액 누적
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(1000, 5000, 10000, 50000).forEach { amt ->
                        OutlinedButton(onClick = { val cur = manualFare.toIntOrNull() ?: 0; manualFare = (cur + amt).toString() }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(vertical = 6.dp), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) {
                            Text(if (amt >= 10000) "+${amt / 10000}만" else "+${amt / 1000}천", fontSize = 12.sp)
                        }
                    }
                    OutlinedButton(onClick = { manualFare = "" }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = muted)) { Text("C", fontSize = 12.sp) }
                }
                if (!isReportMode) {
                    // 추가금(프로모션/포인트콜) — 선택. 플랫폼 이벤트 보너스. 수익에 합산됨
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("추가금", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                        listOf("프로모션", "포인트콜", "팁").forEach { t -> FilterChip(selected = manualPromoType == t, onClick = { manualPromoType = t }, label = { Text(t, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) }
                    }
                    OutlinedTextField(value = manualPromo, onValueChange = { manualPromo = it.filter { c -> c.isDigit() } }, label = { Text("추가금 (선택, 원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    val liveTotal = (manualFare.toIntOrNull() ?: 0) + (manualTip.toIntOrNull() ?: 0) + (manualPromo.toIntOrNull() ?: 0)
                    if (liveTotal > 0) Text("합계 ${String.format("%,d", liveTotal)}원", fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold)
                }
              }
                // [v20] 저장/취소: 필드 스크롤 영역 밖 + imePadding 안 → 키보드가 떠도, 스크롤 안 해도 항상 보임
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { showManualDialog = false }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) { Text("취소") }
                    Button(onClick = {
                        if (manualDest.isNotBlank() || (manualFare.toIntOrNull() ?: 0) > 0) { scope.launch {
                            // [유실 방지] 저장 성공(2xx) 확인 후에만 다이얼로그 닫고 필드 비움. 실패 시 다이얼로그 유지 + 안내(운행은 오프라인 큐가 없어 재입력 필요).
                            var savedBiz: String? = null   // [2026-12-10] 서버가 실제로 넣은 영업일 — 저장 뒤 그 날짜 목록을 연다
                            val ok = withContext(Dispatchers.IO) { try {
                                val json = JSONObject().apply { put("user_id", userId); put("platform", if (isReportMode) "콜제보" else manualPlatform); put("originName", manualOrigin); put("destName", manualDest.ifBlank { "미정" }); put("fare", manualFare.toIntOrNull() ?: 0); put("tip", manualTip.toIntOrNull() ?: 0); put("promo", manualPromo.toIntOrNull() ?: 0); put("promo_type", manualPromoType); put("payment_type", if (isReportMode) "report" else manualPaymentType); put("source", if (isReportMode) "report" else "manual")
                                    /* ★★ [2026-11-22] 기사가 고른 날짜를 business_date 로 **그대로 보낸다.**
                                     *  여태 started_at 만 보내고 영업일은 서버가 추측했다. 기사가 화면에서
                                     *  날짜를 명시적으로 골랐는데 그 선택이 전달되지 않았다.
                                     *  고른 날짜가 곧 그 기사의 영업일이다 — 추측할 일이 아니다. */
                                    if (!isReportMode) put("business_date", manualDate)
                                    run { val nowCal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")); val h = (if (manualHour.isNotEmpty()) manualHour else nowCal.get(Calendar.HOUR_OF_DAY).toString()).padStart(2, '0'); val m = (if (manualMinute.isNotEmpty()) manualMinute else nowCal.get(Calendar.MINUTE).toString()).padStart(2, '0'); val fullSdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()); fullSdf.timeZone = TimeZone.getTimeZone("Asia/Seoul"); val kstDate = fullSdf.parse("${manualDate}T${h}:${m}:00"); val utcSdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); utcSdf.timeZone = TimeZone.getTimeZone("UTC"); put("started_at", utcSdf.format(kstDate!!)) }
                                }
                                val conn = (URL("$SERVER_URL/api/trips/manual").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }; conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.flush() }
                                val okCode = conn.responseCode in 200..299
                                if (okCode) savedBiz = try { JSONObject(conn.inputStream.bufferedReader().readText()).optString("business_date", "").take(10).takeIf { Regex("\\d{4}-\\d{2}-\\d{2}").matches(it) } } catch (e: Exception) { null }
                                okCode
                            } catch (e: Exception) { false } }
                            if (ok) {
                                com.callradar.app.Telemetry.log(teleCtx, "save_trip", "records", ok = true, meta = if (isReportMode) "report" else manualPlatform); showManualDialog = false; val savedDate = manualDate; val savedHour = manualHour; manualOrigin = ""; manualDest = ""; manualFare = ""; manualTip = ""; manualPromo = ""; manualHour = ""; manualMinute = ""; manualPaymentType = "card"; if (!isReportMode) { val effH = if (savedHour.isNotEmpty()) (savedHour.toIntOrNull() ?: 0) else Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")).get(Calendar.HOUR_OF_DAY); val sdfB = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA); sdfB.timeZone = TimeZone.getTimeZone("Asia/Seoul"); val bizCal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")); bizCal.time = sdfB.parse(savedDate)!!; if (effH < dayStartHour) bizCal.add(Calendar.DAY_OF_MONTH, -1); /* ★ [2026-12-10 유저1185] 저장 뒤 앱이 영업일을 **다시 계산**해 그 날짜 목록을 열었다. 서버가 넣은 영업일과
                                 *  어긋나면(새벽 입력·근무 세션이 자정을 넘김) 방금 넣은 운행이 없는 날짜가 열려 "저장이 안 된다"로 보였고,
                                 *  기사가 다시 넣어 2중 기록이 됐다. → 서버가 돌려준 영업일을 그대로 연다. 없을 때만 예전 계산. */
                                val bizDate = savedBiz ?: sdfB.format(bizCal.time); val todayBiz = sdfB.format(Calendar.getInstance(TimeZone.getTimeZone("Asia/Seoul")).apply { add(Calendar.HOUR_OF_DAY, -dayStartHour) }.time); if (bizDate == todayBiz) { dateFilter = "오늘"; customDate = "" } else { customDate = bizDate; dateFilter = "날짜선택" } }; if (!isReportMode) android.widget.Toast.makeText(teleCtx, "저장했어요 · ${customDate.ifBlank { "오늘" }} 기록에 들어갔어요", android.widget.Toast.LENGTH_SHORT).show(); loadData()
                            } else {
                                com.callradar.app.Telemetry.log(teleCtx, "save_trip", "records", ok = false); android.widget.Toast.makeText(teleCtx, "저장 실패 · 네트워크 확인 후 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        } }
                    }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp), colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = Color.Black, fontWeight = FontWeight.Bold) }
                }
              }
              }
            }
        }
    }

    fun loadExpenses() {
        scope.launch {
            try {
                val ym = SimpleDateFormat("yyyy-MM", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date())
                val response = withContext(Dispatchers.IO) { val conn = (URL("$SERVER_URL/api/expenses/$userId?month=$ym").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }; conn.inputStream.bufferedReader().readText() }
                val arr = JSONArray(response); val list = mutableListOf<ExpenseRecord>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val rawTime = obj.optString("created_at", "")
                    val formattedDate = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val date = sdf.parse(rawTime); val out = SimpleDateFormat("MM/dd (E)", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(date!!) } catch (e: Exception) { "" }
                    val isoDate = try { val sdf2 = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf2.timeZone = TimeZone.getTimeZone("UTC"); val d2 = sdf2.parse(rawTime); val out2 = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA); out2.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out2.format(d2!!) } catch (e: Exception) { "" }
                    list.add(ExpenseRecord(obj.optInt("id", 0), obj.optString("category", ""), obj.optInt("amount", 0), obj.optString("expense_type", "business"), obj.optString("memo", ""), formattedDate, obj.optDouble("liters", 0.0), isoDate))
                }
                expenses = list
            } catch (e: Exception) { }
        }
    }
    // [v21] #4 지출·운행 통합: 내역 요약에 지출·순수익 표시 위해 초기 로드
    LaunchedEffect(Unit) { loadExpenses() }

    // 지출 추가 다이얼로그
    if (showExpenseDialog) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { editingExpenseId = null; showExpenseDialog = false }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            DialogImeFix()
            BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              val scrollMaxH = (maxHeight - 150.dp).coerceIn(140.dp, 440.dp)
              Surface(shape = RoundedCornerShape(20.dp), color = AppTheme.card, modifier = Modifier.fillMaxWidth(0.94f)) {
              Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (editingExpenseId != null) "지출 수정" else "지출 추가", color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Column(modifier = Modifier.heightIn(max = scrollMaxH).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // [v6] 지출 날짜 선택 (기본=오늘)
                Text("날짜", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                OutlinedButton(onClick = { showExpenseDatePicker = true }, modifier = Modifier.fillMaxWidth(),
                    border = androidx.compose.foundation.BorderStroke(1.dp, if (expenseDate != todayStr) accent else Color(0xFF374151))) {
                    Text(if (expenseDate == todayStr) "$expenseDate (오늘)" else expenseDate,
                        color = if (expenseDate != todayStr) accent else AppTheme.text, fontSize = 14.sp)
                }
                Text("카테고리", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                // [유저제보] '전기' 추가. 홈에는 🔌전기 버튼이 있는데 수동 입력 카테고리엔 없어서
                //  전기차 기사가 충전량(kWh)을 넣을 데가 없었다. 앞뒤가 안 맞던 것.
                //  칩이 6개라 한 줄에 안 들어간다 → FlowRow 로 자동 줄바꿈(가로 스크롤은 숨은 칩이 생겨 안 좋다).
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { listOf("LPG", "휘발유", "전기", "통행료", "식비", "세차", "주차", "정비", "기타").forEach { c -> FilterChip(selected = expenseCategory == c, onClick = { expenseCategory = c
                    // [2026-12-10 유저1185] 휘발유(하이브리드) — LPG 단가(1,050원)가 그대로 남아 리터×단가가 틀리게 계산되지 않게 따로 기억한다
                    if (editingExpenseId == null) { if (c == "휘발유") lpgPrice = expensePrefs.getInt("gasoline_price", 0).let { if (it > 0) it.toString() else "" } else if (c == "LPG") lpgPrice = expensePrefs.getInt("lpg_price", 1050).toString() } }, label = { Text(c, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
                Text("구분", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("사업지출" to "business", "개인지출" to "personal", "잡지출" to "misc").forEach { (label, value) -> FilterChip(selected = expenseType == value, onClick = { expenseType = value; expenseTaxDeductible = value != "personal" }, label = { Text(label, fontSize = 11.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = if (value == "business") red else if (value == "personal") Color(0xFFF97316) else Color(0xFF8B5CF6), selectedLabelColor = Color.White, containerColor = AppTheme.surface2, labelColor = muted)) } }
                // [v32] 세금적용(경비 인정) 토글 — 세무 리포트 장부 경비에 포함할지. 개인지출은 기본 제외.
                Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("세금 적용 (경비 인정)", fontSize = 13.sp, color = AppTheme.text)
                        Text(if (expenseTaxDeductible) "세무 리포트 장부 경비에 포함돼요" else "경비에서 제외 (절세 계산에 미반영)", fontSize = 10.sp, color = muted)
                    }
                    Switch(checked = expenseTaxDeductible, onCheckedChange = { expenseTaxDeductible = it }, colors = SwitchDefaults.colors(checkedTrackColor = green, checkedThumbColor = Color.White))
                }
                // [유저제보] 충전량 칸 — LPG는 리터(L), 전기는 kWh.
                //  단위만 다르고 구조는 같아서 한 분기로 묶는다(연비·전비 계산에 둘 다 필요).
                val isFuel = expenseCategory == "LPG" || expenseCategory == "휘발유" || expenseCategory == "전기"
                val unitLabel = if (expenseCategory == "전기") "충전량 (kWh)" else "리터 (L)"
                val priceLabel = if (expenseCategory == "전기") "단가 (원/kWh)" else "단가 (원/L)"
                if (isFuel && editingExpenseId != null) {
                    /* [대표 요청 2026-11-17] "리터만 적으면 가격 계산되게."
                     *  수정 화면에는 단가 칸도 계산도 없었다 — 추가 화면에만 있었다.
                     *  그래서 리터를 고치면 금액은 손으로 다시 쳐야 했고, 둘이 어긋난 채 저장되기 쉬웠다.
                     *
                     *  단가는 저장돼 있던 금액÷리터로 역산해 미리 채운다(이 화면을 열 때 1회).
                     *  리터만 고치면 아래에 "금액 ○○원 넣기" 가 뜬다.
                     *  금액을 말없이 덮어쓰지는 않는다 — 영수증에 찍힌 값이 날아가면 안 된다.
                     *  이건 추가 화면에서 이미 지키던 규칙이고, 수정 화면도 같아야 한다. */
                    LaunchedEffect(editingExpenseId) {
                        if (lpgPrice.isBlank()) {
                            val q = expenseLiters.toDoubleOrNull() ?: 0.0
                            val a = expenseAmount.toDoubleOrNull() ?: 0.0
                            if (q > 0.0 && a > 0.0) lpgPrice = Math.round(a / q).toString()
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = expenseLiters, onValueChange = { expenseLiters = it.filter { c -> c.isDigit() || c == '.' } }, label = { Text(unitLabel, color = muted) }, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                        OutlinedTextField(value = lpgPrice, onValueChange = { lpgPrice = it.filter { c -> c.isDigit() } }, label = { Text(priceLabel, color = muted) }, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    }
                    OutlinedTextField(value = expenseAmount, onValueChange = { expenseAmount = it.filter { c -> c.isDigit() } }, label = { Text("금액 (원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))

                    /* [대표 요청] "가스 리터만 넣으면 자동 계산."
                     *  금액 칸이 **비어 있으면** 리터×단가를 바로 채운다 — 그땐 덮어쓸 영수증 값이 없다.
                     *  이미 적힌 금액이 있으면 자동으로 바꾸지 않고 "넣기" 버튼으로만 바꾼다.
                     *  영수증에 찍힌 값이 말없이 사라지면 전표 대조가 불가능해지기 때문이다. */
                    val eQty = expenseLiters.toDoubleOrNull() ?: 0.0
                    val ePrice = lpgPrice.toDoubleOrNull() ?: 0.0
                    val eCalc = if (eQty > 0.0 && ePrice > 0.0) Math.round(eQty * ePrice) else 0L
                    LaunchedEffect(eCalc) {
                        if (eCalc > 0L && expenseAmount.isBlank()) expenseAmount = eCalc.toString()
                    }
                    if (eCalc > 0L && eCalc.toString() != expenseAmount) {
                        OutlinedButton(
                            onClick = { expenseAmount = eCalc.toString() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = green),
                            modifier = Modifier.padding(top = 6.dp)
                        ) { Text("금액 ${String.format("%,d", eCalc)}원 넣기", fontSize = 12.sp) }
                    }
                } else if (isFuel) {
                    // ── [2026-08-29 대표 결정] 연료 입력은 **수동이 기본**이다 ──────────────
                    //  "OCR 기능이 영 좋지 않아. 개발·테스트 시간을 쏟는 건 비효율적 같아."
                    //  칸이 서너 개뿐이라 사진 찍고 기다리고 고치는 게 타이핑보다 오래 걸린다.
                    //  (사진 판독은 '과거 장부 가져오기'에만 남긴다 — 거긴 한 장에 수십 줄이라 수동이 불가능하다.)
                    //
                    //  대신 네 칸을 다 치게 하지 않는다. 부가세·단가는 항등식이라 **둘만 알면 나머지가 나온다.**
                    //  그 산수는 FuelCalc 한 곳에 있고 영수증 카드도 같은 파일을 쓴다
                    //  (정관: 같은 지표의 가드가 파일마다 다르면 이미 사고가 난 것).
                    //
                    // ── [대표 지시] 리터당 할인 칸은 여기서 뺀다 ──────────────────────────
                    //  예전엔 amt = 리터 × (단가 − 할인) 으로 **깎은 금액을 저장**했다. 그래서
                    //   ① 영수증에 찍힌 실결제금액(60,401원)을 넣을 방법이 아예 없었고
                    //   ② 월 누적 할인까지 넣으면 같은 돈을 두 번 빼게 된다.
                    //  할인은 월 요약표에서 `리터당 × 월 총리터` 로 한 번만 계산한다.
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(value = expenseLiters, onValueChange = { expenseLiters = it.filter { c -> c.isDigit() || c == '.' } }, label = { Text(unitLabel, color = muted) }, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                        OutlinedTextField(value = lpgPrice, onValueChange = { lpgPrice = it.filter { c -> c.isDigit() } }, label = { Text(priceLabel, color = muted) }, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    }
                    // 금액 — **영수증에 찍힌 값이 항상 이긴다.** 계산값으로 덮지 않는다.
                    OutlinedTextField(value = expenseAmount, onValueChange = { expenseAmount = it.filter { c -> c.isDigit() } }, label = { Text("금액 (원) · 영수증 그대로", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))

                    // [대표 지시] "저 보여지는 걸 클릭하면 넣을 수 있게."
                    //  빈 칸에 들어갈 계산값을 보여주고, 누르면 그 칸에 들어간다. 적은 값은 안 건드린다.
                    /* [대표 요청 2026-11-17] 추가 화면도 같다 — 리터만 넣으면 금액이 바로 나온다.
                     *  단가는 직전 주유에서 기억해 둔 값(lpg_price)이 미리 들어가 있으므로
                     *  보통은 리터 하나만 치면 끝난다. 금액을 이미 적었으면 건드리지 않는다. */
                    run {
                        val q = expenseLiters.toDoubleOrNull() ?: 0.0
                        val pr = lpgPrice.toDoubleOrNull() ?: 0.0
                        val calc = if (q > 0.0 && pr > 0.0) Math.round(q * pr) else 0L
                        LaunchedEffect(calc) {
                            if (calc > 0L && expenseAmount.isBlank()) expenseAmount = calc.toString()
                        }
                    }
                    val fSug = com.callradar.app.FuelCalc.suggest(
                        com.callradar.app.FuelCalc.Fields(qty = expenseLiters, price = lpgPrice, amount = expenseAmount))
                    val sugChips = listOfNotNull(
                        fSug.amount.takeIf { it.isNotBlank() }?.let { Triple("금액", it, "원") },
                        fSug.qty.takeIf { it.isNotBlank() }?.let { Triple(if (expenseCategory == "전기") "충전량" else "리터", it, if (expenseCategory == "전기") "kWh" else "L") },
                        fSug.price.takeIf { it.isNotBlank() }?.let { Triple("단가", it, "원") }
                    )
                    if (sugChips.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                            sugChips.forEach { (label, v, unit) ->
                                OutlinedButton(
                                    onClick = {
                                        when (label) {
                                            "금액" -> expenseAmount = v
                                            "단가" -> lpgPrice = v
                                            else -> expenseLiters = v
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = green)
                                ) { Text("$label $v$unit 넣기", fontSize = 11.sp) }
                            }
                        }
                    }
                    // 검산 — 기계가 아니라 기사가 눈으로 확인할 근거.
                    val chk = com.callradar.app.FuelCalc.checkLine(
                        com.callradar.app.FuelCalc.Fields(qty = expenseLiters, price = lpgPrice, amount = expenseAmount))
                    // [v53] 고정 높이·단일 줄 — 문구가 바뀔 때마다 다이얼로그가 흔들리던 것 방지.
                    Box(modifier = Modifier.fillMaxWidth().height(30.dp), contentAlignment = Alignment.CenterStart) {
                        if (chk.isNotEmpty()) Text(chk, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = green, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    OutlinedTextField(value = expenseAmount, onValueChange = { expenseAmount = it.filter { c -> c.isDigit() } }, label = { Text("금액 (원)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next), keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) { listOf(5000, 10000, 30000, 50000, 100000).forEach { amount -> OutlinedButton(onClick = { expenseAmount = amount.toString() }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text(if (amount >= 10000) "${amount/10000}만" else "${amount/1000}천", fontSize = 11.sp) } } }
                }
                OutlinedTextField(value = expenseMemo, onValueChange = { expenseMemo = it }, label = { Text("메모 (선택)", color = muted) }, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }), singleLine = true, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
              }
                // [v20] 저장/취소: 필드 스크롤 밖 + imePadding 안 → 스크롤 안 해도 항상 보임
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { editingExpenseId = null; showExpenseDialog = false }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) { Text("취소") }
                    Button(onClick = {
                        val editId = editingExpenseId
                        // [유저제보] 전기(kWh)도 LPG와 같은 계산 구조를 쓴다.
                        // isFuel 은 위 입력칸 스코프(스크롤 Column) 안에서 끝난다 — 여기서 다시 판단한다.
                        val isFuelSave = expenseCategory == "LPG" || expenseCategory == "휘발유" || expenseCategory == "전기"
                        val isLpg = isFuelSave && editId == null
                        val liters = expenseLiters.toDoubleOrNull() ?: 0.0
                        val price = lpgPrice.toIntOrNull() ?: 0
                        // [2026-08-29] 금액은 **적은 값이 우선**이다. 예전엔 연료일 때 리터×단가로 계산해
                        //  덮어썼는데, 그래서 ① 영수증 실결제금액을 넣을 수 없었고
                        //  ② **리터를 안 적으면 amt=0 이라 저장이 통째로 실패**했다.
                        //  (리터 없는 연료 지출 행이 남아 평균 단가를 3배로 부풀린 8/28 버그의 뿌리다.)
                        //  이제 금액만 적어도 저장되고, 비었으면 산수로 채운다.
                        val typedAmt = expenseAmount.toIntOrNull() ?: 0
                        val amt = if (typedAmt > 0) typedAmt else if (isFuelSave)
                            (com.callradar.app.FuelCalc.suggest(com.callradar.app.FuelCalc.Fields(
                                qty = expenseLiters, price = lpgPrice, amount = expenseAmount)).amount.toIntOrNull() ?: 0)
                            else 0
                        if (amt > 0) {
                            // 단가는 **리터가 있을 때만** 저장한다. 리터가 없으면 그 단가는 근거가 없다.
                            if (isLpg && expenseCategory == "LPG" && liters > 0 && price > 0) expensePrefs.edit().putInt("lpg_price", price).apply(); if (isLpg && expenseCategory == "휘발유" && liters > 0 && price > 0) expensePrefs.edit().putInt("gasoline_price", price).apply()   // 휘발유 단가가 LPG 기본 단가를 덮지 않게
                            val memoFull = expenseMemo
                            val cat = expenseCategory; val etype = expenseType; val taxD = expenseTaxDeductible; val edate = expenseDate
                            val litersF = if (isLpg) liters else 0.0; val ppl = if (isLpg) price else 0
                            if (editId != null) {
                                // [지출수정] 기존 항목 PUT 업데이트. 온라인 필요.
                                //  [2026-11-17] 날짜도 보낸다. 예전엔 일부러 뺐는데, 그래서 기사가
                                //   날짜를 고쳐도 조용히 안 바뀌었다 — 고칠 수 있게 칸은 보여주면서.
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        try {
                                            // [유저제보] 리터를 같이 보낸다. 예전엔 PUT 본문에 아예 없어서
                                            //  수정만 하면 리터가 사라졌다(연비·정산이 틀어지는 원인).
                                            val json = JSONObject().apply { put("user_id", userId); put("category", cat); put("amount", amt); put("expense_type", etype); put("tax_deductible", taxD); put("memo", memoFull); put("liters", expenseLiters.toDoubleOrNull() ?: 0.0); put("expense_date", edate); if (isLpg) put("price_per_liter", ppl) }
                                            val conn = (URL("$SERVER_URL/api/expenses/$editId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                                            conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.flush() }
                                            conn.responseCode in 200..299
                                        } catch (e: Exception) { false }
                                    }
                                    if (!ok) android.widget.Toast.makeText(ctx, "수정 실패 · 온라인에서 다시 시도해 주세요", android.widget.Toast.LENGTH_SHORT).show()
                                    editingExpenseId = null; showExpenseDialog = false; expenseAmount = ""; expenseLiters = ""; expenseMemo = ""; loadExpenses()
                                }
                            } else {
                            val cuid = java.util.UUID.randomUUID().toString()   // 멱등키: 온라인 POST와 오프라인 큐가 같은 uuid → 서버가 중복 무시
                            // [오프라인 유실 방지] 전송 먼저 시도 → 실패하면 로컬 큐에 저장(같은 uuid) → 다음 실행 때 재전송(중복 없음).
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    try {
                                        val json = JSONObject().apply { put("user_id", userId); put("category", cat); put("amount", amt); put("expense_type", etype); put("tax_deductible", taxD); put("memo", memoFull); put("expense_date", edate); put("client_uuid", cuid); if (isLpg) { put("liters", litersF); put("price_per_liter", ppl) } }
                                        val conn = (URL("$SERVER_URL/api/expenses").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                                        conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.flush() }
                                        conn.responseCode in 200..299
                                    } catch (e: Exception) { false }
                                }
                                if (!ok) {
                                    withContext(Dispatchers.IO) { try { com.callradar.app.LocalTripDatabase.getInstance(ctx).savePendingExpense(userId.toString(), cat, amt, etype, memoFull, litersF, ppl, taxD, edate, cuid) } catch (e: Exception) {} }
                                    android.widget.Toast.makeText(ctx, "오프라인 저장됨 · 온라인 시 자동 전송돼요", android.widget.Toast.LENGTH_SHORT).show()
                                }
                                showExpenseDialog = false; expenseAmount = ""; expenseLiters = ""; expenseMemo = ""; loadExpenses()
                            }
                            }
                        }
                    }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp), colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = Color.Black, fontWeight = FontWeight.Bold) }
                }
              }
              }
            }
        }
    }

    // [2026-08-29] 리터당 할인액 — 요약표에서 눌러 넣는다.
    //  총할인액은 저장하지 않는다. `리터당 × 월 총리터` 로 **항상 다시 계산**되므로
    //  월 중에 주유가 늘어도 자동으로 맞는다(굳혀 저장하면 그 순간부터 틀어진다).
    val fuelLitersAllPreview = expenses.filter { it.category == "LPG" || it.category == "전기" }.sumOf { it.liters }
    val fuelSpendPreview = expenses.filter { it.category == "LPG" || it.category == "전기" }.sumOf { it.amount }
    if (showLpgSheet2) {
        LpgSettlementDialog(liters = fuelLitersAllPreview, receipt = fuelSpendPreview,
            onDismiss = { showLpgSheet2 = false })
    }

    // 지출 삭제 확인
    if (showDeleteExpense && deletingExpense != null) {
        AlertDialog(onDismissRequest = { showDeleteExpense = false },
            title = { Text("삭제", color = AppTheme.text, fontWeight = FontWeight.Bold) },
            text = { Text("이 지출 기록을 삭제합니다.", color = Color(0xFF9CA3AF), fontSize = 14.sp) },
            confirmButton = { Button(onClick = { val exp = deletingExpense!!; scope.launch { try { withContext(Dispatchers.IO) { val json = JSONObject().apply { put("user_id", userId) }; val conn = (URL("$SERVER_URL/api/expenses/${exp.id}").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { requestMethod = "DELETE"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }; conn.outputStream.write(json.toString().toByteArray()); conn.responseCode }; loadExpenses() } catch (e: Exception) { } }; showDeleteExpense = false }, colors = ButtonDefaults.buttonColors(containerColor = red)) { Text("삭제", color = AppTheme.text) } },
            dismissButton = { OutlinedButton(onClick = { showDeleteExpense = false }) { Text("취소") } }, containerColor = AppTheme.card)
    }

    Column(modifier = Modifier.fillMaxSize().background(bg)) {
        // 헤더 (컴팩트)
        Row(modifier = Modifier.fillMaxWidth().background(card).padding(top = if (embedded) 6.dp else 48.dp, bottom = 10.dp, start = 14.dp, end = 14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("내역", "월별", "지출").forEachIndexed { index, title -> FilterChip(selected = selectedTab == index, onClick = { selectedTab = index; if (index == 2) loadExpenses() }, label = { Text(title, fontSize = 12.sp) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) } }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                // [v19] 실적 가져오기 (카메라/갤러리/파일 → 확인표) — 모든 탭에서 진입
                CaptureButton()   // [v92] 하루 매출·내역 캡처 — 톡방에 올리는 게 대부분 이 화면이다
                TextButton(onClick = { com.callradar.app.ImageImportActivity.start(ctx) }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("📥 가져오기", fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold) }
                /* ★★ [2026-11-22] todayStr 은 remember 라 **화면이 처음 만들어질 때 한 번만** 계산된다.
                 *  앱을 켜둔 채 자정을 넘기면 어제 날짜가 그대로 박혀 있다.
                 *  실측: 11/22 07:49 에 넣은 길빵 78,900원이 11/20 칸으로 들어갔다.
                 *  야간 기사는 자정을 넘겨 입력하는 게 일상이라 이게 상시 어긋난다.
                 *  → 누르는 그 순간의 날짜로 다시 계산한다. */
                if (selectedTab == 0) { TextButton(onClick = { isReportMode = false
                    manualDate = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                        .apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(Date()); manualOrigin = ""; manualDest = ""; manualFare = ""; manualTip = ""; manualPromo = ""; manualHour = ""; manualMinute = ""; manualPaymentType = "card"; showManualDialog = true }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("+ 추가", fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold) } }
                if (selectedTab == 2) { TextButton(onClick = { editingExpenseId = null; expenseCategory = "LPG"; expenseDate = todayStr; expenseAmount = ""; expenseMemo = ""; expenseType = "business"; showExpenseDialog = true }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("+ 지출", fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold) } }
            }
        }
        when (selectedTab) {
            0 -> {
                // 날짜 필터 (컴팩트)
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("전체", "오늘", "어제").forEach { filter -> FilterChip(selected = dateFilter == filter, onClick = { dateFilter = filter }, label = { Text(filter, fontSize = 11.sp) }, modifier = Modifier.height(30.dp), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted)) }
                    FilterChip(selected = dateFilter == "날짜선택", onClick = { showDatePicker = true }, label = { Text(if (dateFilter == "날짜선택" && customDate.isNotEmpty()) customDate.substring(5) else "\uD83D\uDCC5", fontSize = 11.sp) }, modifier = Modifier.height(30.dp), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
                    Spacer(Modifier.weight(1f))
                    Surface(onClick = { try { com.callradar.app.MeterReceiptActivity.start(ctx) } catch (e: Exception) {} }, shape = RoundedCornerShape(15.dp), color = Color(0xFF1E3A2E), modifier = Modifier.height(30.dp)) {
                        Row(modifier = Modifier.padding(horizontal = 12.dp).fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) { Text("\uD83E\uDDFE 전표", fontSize = 11.sp, color = Color(0xFF6EE7B7), fontWeight = FontWeight.Bold) }
                    }
                }
                // 요약 (홈 스타일)
                if (dateFilter != "전체" && (trips.isNotEmpty() || extras.isNotEmpty())) {
                    // [v58] 홈(/api/today)과 동일하게 총매출 = fare+팁+프로모(보너스). 예전 fare만 합산 → 홈과 불일치(124 6,000원차) 해소.
                    val tripFare = trips.sumOf { it.fare + it.promo + it.toll /* 팁은 별개 소득(2026-08-23 결정) — 서버 합계와 맞춘다 */ }
                    val extraSum = extras.sumOf { it.amount }            // [2026-12-03] 퀘스트 — 매출엔 넣고 평균엔 안 넣는다
                    val totalFare = tripFare + extraSum
                    val bonus = trips.sumOf { it.tip + it.promo }   // 프로모션·호출료 등 보너스
                    // [v7] 현금 별도 집계 — 현금은 회사 미납부(기사 실수입), 카드/플랫폼과 분리해 보여줌
                    val cashFare = trips.filter { it.paymentType == "cash" }.sumOf { it.fare + it.promo + it.toll /* 팁은 별개 소득(2026-08-23 결정) — 서버 합계와 맞춘다 */ }
                    val cardFare = totalFare - cashFare - extraSum
                    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(10.dp)) {
                        Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("${trips.size}", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = AppTheme.text); Text("운행", fontSize = 10.sp, color = muted) }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("${String.format("%,d", totalFare)}", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = green); Text("총매출", fontSize = 10.sp, color = muted) }
                                if (tripFare > 0 && trips.isNotEmpty()) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("${String.format("%,d", tripFare / trips.size)}", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = accent); Text("평균", fontSize = 10.sp, color = muted) } }
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("\uD83D\uDCB3 ${String.format("%,d", cardFare)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF60A5FA)); Text("카드/플랫폼", fontSize = 9.sp, color = muted) }
                                if (cashFare > 0) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("\uD83D\uDCB5 ${String.format("%,d", cashFare)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24)); Text("현금(내 몫)", fontSize = 9.sp, color = muted) } }
                                if (bonus > 0) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("🎁 ${String.format("%,d", bonus)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = accent); Text("보너스(프로모·호출료)", fontSize = 9.sp, color = muted) } }
                            }
                            if (extraSum > 0) {
                                Text("🏆 퀘스트 ${String.format("%,d", extraSum)}원 포함 (운행 수·평균에는 안 들어가요)", fontSize = 11.sp, color = accent,
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            }
                            // [v21] #4 지출·운행 통합: 같은 기간 지출·순수익
                            run {
                                val fd0 = getFilterDate()
                                val mmdd = fd0?.let { if (it.length >= 10) it.substring(5).replace("-", "/") else null }
                                val periodExpense = if (mmdd != null) expenses.filter { it.date.startsWith(mmdd) }.sumOf { it.amount } else 0
                                if (periodExpense > 0) {
                                    HorizontalDivider(color = Color(0xFF374151), modifier = Modifier.padding(vertical = 6.dp))
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("-${String.format("%,d", periodExpense)}", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFFEF4444)); Text("지출", fontSize = 10.sp, color = muted) }
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("${String.format("%,d", totalFare - periodExpense)}", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = green); Text("순수익", fontSize = 10.sp, color = muted) }
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            var shareWithAmount by remember { mutableStateOf(false) }
                            Row(modifier = Modifier.fillMaxWidth().clickable { shareWithAmount = !shareWithAmount }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = shareWithAmount, onCheckedChange = { shareWithAmount = it }, colors = CheckboxDefaults.colors(checkedColor = accent))
                                Text("금액 포함해서 공유", fontSize = 12.sp, color = AppTheme.text)
                            }
                            OutlinedButton(onClick = { shareDayRecordsImage(ctx, ((getFilterDate() ?: dateFilter) + " 운행기록"), trips.reversed(), shareWithAmount) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text(if (shareWithAmount) "📷 하루 기록 공유 (금액 포함)" else "📷 하루 기록 공유 (금액 제외)", fontSize = 12.sp) }
                        }
                    }
                }
                if (getFilterDate() != null) {
                    TextButton(onClick = { showAddQuest = true }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("🏆 퀘스트 직접 추가", fontSize = 12.sp, color = accent) }
                }
                if (isLoading) { Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = accent) } }
                else if (trips.isEmpty() && extras.isEmpty()) { Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("\uD83D\uDE96", fontSize = 48.sp); Spacer(Modifier.height(12.dp)); Text("운행 기록이 없어요", fontSize = 14.sp, color = muted) } } }
                else {
                    LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        // [2026-12-03] 퀘스트 줄 — 운행과 모양을 다르게. 눌러서 삭제한다.
                        itemsIndexed(extras) { _, x ->
                            Card(modifier = Modifier.fillMaxWidth().clickable { deletingExtra = x }, colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.10f)), shape = RoundedCornerShape(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(modifier = Modifier.size(34.dp).background(accent.copy(alpha = 0.2f), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) { Text("🏆", fontSize = 15.sp) }
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${x.platform} 퀘스트 · ${x.title}", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppTheme.text, maxLines = 1)
                                        Text("${x.time}" + (if (x.source == "manual") " · 직접 입력" else "") + "  (운행 아님)", fontSize = 11.sp, color = muted)
                                    }
                                    Text("+${String.format("%,d", x.amount)}원", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = accent)
                                }
                            }
                        }
                        itemsIndexed(trips) { _, trip ->
                            Card(modifier = Modifier.fillMaxWidth().clickable { editingTrip = trip; editDest = trip.destination; editOrigin = trip.origin; editFare = if (trip.fare > 0) trip.fare.toString() else ""; editPaymentType = trip.paymentType; editPlatform = trip.platform; editHour = trip.time.split(":").getOrElse(0) { "" }; editMinute = trip.time.split(":").getOrElse(1) { "" }; editDate = trip.rawDate.ifEmpty { todayStr }; editTip = if (trip.tip > 0) trip.tip.toString() else ""; editToll = if (trip.toll > 0) trip.toll.toString() else ""; editPromo = if (trip.promo > 0) trip.promo.toString() else ""; editPromoType = trip.promoType.ifBlank { "프로모션" }; showEditDialog = true }, colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val payTintX = when (trip.paymentType) { "card" -> accent; "cash" -> green; else -> muted }
                                    val payLabelX = when (trip.paymentType) { "card" -> "💳"; "cash" -> "💵"; else -> "🚕" }
                                    Box(modifier = Modifier.size(34.dp).background(payTintX.copy(alpha = 0.15f), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) { Text(payLabelX, fontSize = 15.sp) }
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (trip.origin.isNotEmpty()) { Text(trip.origin.take(6), fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(" \u2192 ", fontSize = 12.sp, color = muted) }
                                            Text(trip.destination.take(12), fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        val payLabel = when (trip.paymentType) { "card" -> "\uD83D\uDCB3"; "cash" -> "\uD83D\uDCB5"; else -> "" }
                                        val timeDisplay = if (trip.endTime.isNotEmpty()) "${trip.time}~${trip.endTime}" else trip.time
                                        /* [2026-11-18] 의심스러운 운행은 목록에서 먼저 묻는다.
                                         *  여태 앱은 이상한 기록도 조용히 보여줬고, 기사는 전표를 뽑아야 알았다.
                                         *  실측(내 계정 7일): 1분 이하 6건 · 금액 0원 2건이 섞여 있었고
                                         *  그중 #71737 은 연속배차 오탐이었다(승차가 없었다).
                                         *  0원은 '금액입력'이 이미 띄우므로, 여기서는 **1분 이하**만 짚는다 —
                                         *  픽업 직후 취소나 오탐일 확률이 높고, 맞다면 기사가 바로 지울 수 있다. */
                                        val tooShort = trip.startMs > 0L && trip.endMs > trip.startMs &&
                                            (trip.endMs - trip.startMs) < 90_000L && trip.fare > 0
                                        if (tooShort) Text("\u26A0\uFE0F 1분짜리 운행이에요 — 승차가 맞나요?",
                                            fontSize = 10.5.sp, color = red, fontWeight = FontWeight.Bold)
                                        Text("${trip.platform} $payLabel \u00B7 ${trip.date} \u00B7 $timeDisplay", fontSize = 11.sp, color = muted)
                                        // [\uD1B5\uD589\uB8CC] \uC190\uB2D8\uC774 \uB0B8 \uC694\uAE08\uC774 \uC544\uB2C8\uB77C \uAE30\uC0AC\uAC00 \uB300\uC2E0 \uB0B8 \uBE44\uC6A9 \u2014 \uB9E4\uCD9C\uACFC \uD5F7\uAC08\uB9AC\uC9C0 \uC54A\uAC8C \uB530\uB85C \uD45C\uC2DC
                                        if (trip.toll > 0) Text("\uD83D\uDEE3\uFE0F \uD1B5\uD589\uB8CC ${String.format("%,d", trip.toll)}\uC6D0", fontSize = 11.sp, color = Color(0xFF60A5FA))
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        if (trip.fare > 0) { Text("${String.format("%,d", trip.fare)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = green) }
                                        else { Text("금액입력", fontSize = 12.sp, color = accent, modifier = Modifier.clickable { quickFareTrip = trip; quickFareInput = ""; quickFarePlatform = ""; showQuickFare = true }) }
                                        // [#592 제보] promoType이 "null" 문자열/공백이면 그대로 노출되던 문제 → 팁·추가금 구분 라벨로 정리
                                        if (trip.tip + trip.promo > 0) {
                                            val ptLabel = trip.promoType.takeIf { it.isNotBlank() && it != "null" }
                                                ?: when { trip.tip > 0 && trip.promo > 0 -> "팁·추가금"; trip.tip > 0 -> "팁"; else -> "추가금" }
                                            Text("+${String.format("%,d", trip.tip + trip.promo)} $ptLabel", fontSize = 10.sp, color = accent)
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    TextButton(onClick = { shareTrip(ctx, trip.origin, trip.destination, trip.time.split(":").getOrElse(0) { "" }, trip.time.split(":").getOrElse(1) { "" }, if (trip.fare > 0) trip.fare.toString() else "") }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(28.dp)) { Text("🔗", fontSize = 14.sp) }
                                    TextButton(onClick = { deletingTrip = trip; showDeleteConfirm = true }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(28.dp)) { Text("\uD83D\uDDD1", fontSize = 13.sp) }
                                }
                            }
                        }
                    }
                }
            }
            1 -> CalendarView(userId = userId)   // [v54] 월별 = 정산+달력. 실수령은 홈에만(중복 제거).
            2 -> {
                // 지출 탭
                val businessTotal = expenses.filter { it.expenseType == "business" }.sumOf { it.amount }
                val personalTotal = expenses.filter { it.expenseType == "personal" }.sumOf { it.amount }
                // [v53 4-b] LPG 총 리터 요약 — 도급·법인 기사용.
                val lpgLiters = expenses.filter { it.category == "LPG" }.sumOf { it.liters }
                /* [2026-08-29] 할인은 지출 행이 아니라 여기서 한 번만 뺀다 —
                 *  지출 행 금액은 영수증 그대로라 이중차감이 원리적으로 불가능하다.
                 *  [2026-11-17] 그 계산은 LpgSettle 로 옮겼다. 기사 유형(도급·월급제·개인·조합)에 따라
                 *  할인이 있는지부터 달라져서, 한 곳에서 판단해야 두 화면이 같은 말을 한다. */
                val fuelLitersAll = expenses.filter { it.category == "LPG" || it.category == "전기" }.sumOf { it.liters }
                // 연료 지출 합계 — 리터를 안 적은 행도 **금액은 실제로 나간 돈**이라 여기엔 다 들어간다.
                val fuelSpend = expenses.filter { it.category == "LPG" || it.category == "전기" }.sumOf { it.amount }
                // [대표 지시] 리터 미입력은 붉게 표기하고 몇 건인지 알린다. 과거 데이터는 덮어쓰지 않고 기사가 채우게 한다.
                val fuelNoLiters = expenses.count { (it.category == "LPG" || it.category == "전기") && it.liters <= 0.0 }
                // [유저제보] 전기차 기사용 — 충전량(kWh) 합계와 평균 단가.
                //  LPG와 같은 liters 칸에 저장되지만 단위가 다르므로 카테고리로 갈라서 보여준다.
                val elecKwh = expenses.filter { it.category == "전기" }.sumOf { it.liters }
                // [2026-08-28 계산 오류 수정] 평균 단가의 분자·분모 표본이 서로 달랐다.
                //  리터(kWh)는 **입력한 행만** 더하는데 금액은 **전부** 더해서, 리터 칸을 비운 지출이 하나만 있어도
                //  단가가 부풀었다. 예: 5만원짜리 LPG 3건 중 한 건만 45L 입력 → 150,000/45 = 3,333원/L
                //  (실제 LPG 는 1,100원대). 전기는 더 심해서 1,500원/kWh 까지 나온다(실제 300원대).
                //  화면 문구가 "평균 N원/L"이라 기사는 이걸 주유소 단가로 읽는다 → 금액도 리터가 있는 행만 더한다.
                val elecCost = expenses.filter { it.category == "전기" && it.liters > 0 }.sumOf { it.amount }
                val lpgCost = expenses.filter { it.category == "LPG" && it.liters > 0 }.sumOf { it.amount }
                if (businessTotal > 0 || personalTotal > 0) {
                    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(10.dp)) {
                        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                            if (businessTotal > 0) { Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("사업지출", fontSize = 13.sp, color = muted); Text("-${String.format("%,d", businessTotal)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = red) } }
                            if (personalTotal > 0) { Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("개인지출", fontSize = 13.sp, color = muted); Text("-${String.format("%,d", personalTotal)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF97316)) } }
                            HorizontalDivider(color = Color(0xFF374151), modifier = Modifier.padding(vertical = 4.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("총 지출", fontSize = 13.sp, color = AppTheme.text); Text("-${String.format("%,d", businessTotal + personalTotal)}원", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = red) }
                            if (lpgLiters > 0) {
                                HorizontalDivider(color = Color(0xFF374151), modifier = Modifier.padding(vertical = 4.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("⛽ LPG 총 리터", fontSize = 13.sp, color = muted)
                                    // 평균 단가를 같이 보여준다 — 리터만 있으면 비싸게 넣었는지 알 수가 없다.
                                    Text("${String.format("%.1f", lpgLiters)}L" + (if (lpgCost > 0) "  ·  평균 ${String.format("%,d", (lpgCost / lpgLiters).toInt())}원/L" else ""),
                                        fontSize = 14.sp, fontWeight = FontWeight.Bold, color = accent)
                                }
                            }
                            // [유저제보] 전기차 기사 — 충전량 합계. LPG와 별도 줄로 둔다(단위가 달라 합치면 안 된다).
                            if (elecKwh > 0) {
                                HorizontalDivider(color = Color(0xFF374151), modifier = Modifier.padding(vertical = 4.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("🔌 전기 총 충전량", fontSize = 13.sp, color = muted)
                                    Text("${String.format("%.1f", elecKwh)}kWh" + (if (elecCost > 0) "  ·  평균 ${String.format("%,d", (elecCost / elecKwh).toInt())}원/kWh" else ""),
                                        fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF3B82F6))
                                }
                            }

                            // ── [2026-08-29 대표 지시] 연료비 정산 ────────────────────────────
                            //  "지금 있는 리터당 할인액 그 칸을 지우고, 지금 새로 만드는 자리에 넣기:
                            //   리터당할인액 × 월 총사용리터 = 총할인액"
                            //  지출 금액은 영수증 그대로 두고 할인은 여기서 딱 한 번 곱한다.
                            if (fuelSpend > 0) {
                                HorizontalDivider(color = Color(0xFF374151), modifier = Modifier.padding(vertical = 4.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("연료 지출 합계", fontSize = 13.sp, color = muted)
                                    Text("-${String.format("%,d", fuelSpend)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = red)
                                }
                                /* [2026-11-17] 여기도 같은 'LPG 정산' 화면을 연다.
                                 *  전에는 이 카드 안에만 할인 입력이 있었다 — 기사가 LPG 금액을 보는
                                 *  월별 탭에는 없어서, 같은 LPG를 두 화면이 다른 금액으로 말했다. */
                                val lpgRes2 = com.callradar.app.screen.LpgSettle.compute(ctx, fuelLitersAll, fuelSpend)
                                Row(modifier = Modifier.fillMaxWidth().clickable { showLpgSheet2 = true }.padding(vertical = 3.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("LPG 정산 (${lpgRes2.payer.label})", fontSize = 13.sp, color = muted)
                                    Text(if (lpgRes2.discount > 0 || lpgRes2.refund > 0 || lpgRes2.payer == LpgPayer.SALARY) "고치기  ✏️" else "눌러서 맞추기  ✏️",
                                        fontSize = 13.sp, fontWeight = FontWeight.Bold, color = accent)
                                }
                                if (lpgRes2.payer == LpgPayer.SALARY) {
                                    Text("가스는 회사 부담 — 내 부담에 넣지 않습니다", fontSize = 11.sp, color = green)
                                } else if (lpgRes2.discount > 0 || lpgRes2.refund > 0) {
                                    if (lpgRes2.discount > 0) Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("회사 할인", fontSize = 12.sp, color = muted)
                                        Text("+${String.format("%,d", lpgRes2.discount)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = green)
                                    }
                                    if (lpgRes2.refund > 0) Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(if (lpgRes2.payer == LpgPayer.PERSONAL) "유가보조금" else "환급 / 보조금", fontSize = 12.sp, color = muted)
                                        Text("+${String.format("%,d", lpgRes2.refund)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = green)
                                    }
                                    HorizontalDivider(color = Color(0xFF374151), modifier = Modifier.padding(vertical = 4.dp))
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("월 실부담", fontSize = 13.sp, color = AppTheme.text)
                                        Text("-${String.format("%,d", lpgRes2.net)}원", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = red)
                                    }
                                }
                                // 리터 미입력 경고 — 할인·연비·평균단가가 전부 리터를 분모로 쓴다.
                                if (fuelNoLiters > 0) {
                                    Text("⚠️ 충전량이 빠진 연료 지출 ${fuelNoLiters}건 — 목록에서 붉은 항목을 눌러 채워 주세요",
                                        fontSize = 11.sp, color = red, fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(top = 6.dp))
                                }
                            }
                        }
                    }
                }
                if (expenses.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("💰", fontSize = 48.sp); Spacer(Modifier.height(12.dp)); Text("지출 기록이 없어요", fontSize = 14.sp, color = muted); Spacer(Modifier.height(8.dp)); TextButton(onClick = { editingExpenseId = null; expenseCategory = if (myFuel == "ev") "전기" else "LPG"; expenseAmount = ""; expenseMemo = ""; expenseType = "business"; showExpenseDialog = true }) { Text("+ 지출 추가하기", color = accent) } } }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(expenses) { _, exp ->
                            Card(modifier = Modifier.fillMaxWidth().clickable { editingExpenseId = exp.id; expenseCategory = exp.category; expenseAmount = exp.amount.toString(); expenseType = exp.expenseType; expenseTaxDeductible = exp.expenseType != "personal"; expenseMemo = exp.memo
                                // [유저제보] 수정 화면에 리터 칸이 없었다. 원본 리터를 채워 넣는다.
                                //  ExpenseRecord 는 예전부터 liters 를 들고 있었는데 프리필을 안 해서
                                //  "원본 리터가 없다"는 전제로 칸까지 숨겨져 있었다.
                                expenseLiters = if (exp.liters > 0) (if (exp.liters % 1.0 == 0.0) exp.liters.toInt().toString() else exp.liters.toString()) else ""
                                lpgPrice = ""   // 단가는 비워 둔다 — 수정 화면이 금액÷리터로 역산해 채운다
                                expenseDate = exp.isoDate.ifBlank { todayStr }   // 안 채우면 직전 값(오늘)이 남는다
                                showExpenseDialog = true }, colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(when(exp.category) { "LPG" -> "⛽"; "전기" -> "🔌"; "식비" -> "🍚"; "세차" -> "🚿"; "주차" -> "🅿️"; else -> "📝" }, fontSize = 16.sp)
                                            Text(exp.category, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                                            // [v53] 충전량 표시(도급·법인 기사). [유저제보] 전기는 kWh 로 — 단위가 틀리면 안 읽힌다.
                                            if (exp.liters > 0) Text(String.format("%.1f", exp.liters) + (if (exp.category == "전기") "kWh" else "L"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (exp.category == "전기") Color(0xFF3B82F6) else accent)
                                            // [2026-08-29 대표 지시] 리터 미입력은 **붉게** 표기한다.
                                            //  할인·연비·평균단가가 전부 리터를 분모로 쓰는데, 빠진 행이 섞이면
                                            //  분자만 커져 단가가 부풀었다(8/28 평균단가 3배 버그). 과거 값을 임의로
                                            //  채워 넣지 않고 **기사가 채우게** 한다 — 실제 충전량은 우리가 알 수 없다.
                                            else if (exp.category == "LPG" || exp.category == "전기")
                                                Text(if (exp.category == "전기") "kWh 미입력" else "리터 미입력",
                                                    fontSize = 11.sp, fontWeight = FontWeight.Bold, color = red)
                                            Card(colors = CardDefaults.cardColors(containerColor = if (exp.expenseType == "business") Color(0xFF7F1D1D) else Color(0xFF78350F)), shape = RoundedCornerShape(4.dp)) { Text(if (exp.expenseType == "business") "사업" else "개인", fontSize = 9.sp, color = AppTheme.text, modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)) }
                                        }
                                        Text("${exp.date}${if (exp.memo.isNotEmpty()) " · ${exp.memo}" else ""}", fontSize = 11.sp, color = muted)
                                    }
                                    Text("-${String.format("%,d", exp.amount)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (exp.expenseType == "business") red else Color(0xFFF97316))
                                    Spacer(Modifier.width(8.dp))
                                    TextButton(onClick = { deletingExpense = exp; showDeleteExpense = true }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(28.dp)) { Text("🗑", fontSize = 13.sp) }
                                }
                            }
                        }
                    }
                }
            }
            // [v54 4-c] 월급 탭 제거 — 실수령 요약은 월별(index 1) 상단 카드로 이동, 상세 입력은 명세서 버튼.
        }
    }
}

@Composable
private fun CalendarView(userId: String) {
    val bg = AppTheme.bg; val card = AppTheme.card; val accent = Color(0xFFF59E0B); val green = Color(0xFF10B981); val muted = Color(0xFF6B7280); val red = Color(0xFFEF4444)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    var yearMonth by remember { mutableStateOf(SimpleDateFormat("yyyy-MM", Locale.KOREA).format(Date())) }
    var dailyMap by remember { mutableStateOf<Map<String, DailyRecord>>(emptyMap()) }
    var monthLpgAmount by remember { mutableStateOf(0) }
    var monthLpgLiters by remember { mutableStateOf(0.0) }
    var monthBusinessExp by remember { mutableStateOf(0) }
    val monthPrefs = ctx.getSharedPreferences("callradar_prefs", android.content.Context.MODE_PRIVATE)
    val lpgRefundRate = monthPrefs.getInt("lpg_refund_rate", 0)
    var showLpgSheet by remember { mutableStateOf(false) }
    var lpgSheetTick by remember { mutableStateOf(0) }   // 저장 후 다시 계산하게 하는 신호
    val monthDriverType = monthPrefs.getString("driver_type", "personal") ?: "personal"
    val monthDayStart = monthPrefs.getInt("day_start_hour", 0)   // [v19] 영업일 시작(야간·일차 기사)

    fun loadMonthExpense(ym: String) {
        scope.launch {
            try {
                val resp = withContext(Dispatchers.IO) { val conn = (URL("$SERVER_URL/api/expenses/summary/$userId?month=$ym").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }; conn.inputStream.bufferedReader().readText() }
                val j = JSONObject(resp)
                monthLpgAmount = j.optInt("lpgAmount", 0)
                monthLpgLiters = j.optDouble("lpgLiters", 0.0)
                monthBusinessExp = j.optInt("business", 0)
            } catch (e: Exception) { }
        }
    }
    var isLoading by remember { mutableStateOf(true) }
    var selectedDate by remember { mutableStateOf<String?>(null) }
    var selectedTrips by remember { mutableStateOf<List<TripRecord>>(emptyList()) }
    var isLoadingTrips by remember { mutableStateOf(false) }
    var dayExpense by remember { mutableStateOf(0) }   // [v19] 선택 날짜 지출 합계 (그날 순수익 계산용)
    // [스크롤보존] 수정/추가 저장 후 월 리로드(isLoading 토글)에도 기록 리스트 스크롤 위치 유지 — 맨 위로 튀지 않게.
    val listScroll = rememberScrollState()

    fun loadMonth(ym: String) { scope.launch { isLoading = true; try { val response = withContext(Dispatchers.IO) { val conn = (URL("$SERVER_URL/api/stats/daily/$userId?month=$ym&dayStart=$monthDayStart").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }; conn.inputStream.bufferedReader().readText() }; val arr = JSONArray(response); val map = mutableMapOf<String, DailyRecord>(); for (i in 0 until arr.length()) { val obj = arr.getJSONObject(i); val date = obj.optString("date", "").take(10); map[date] = DailyRecord(date, obj.optInt("trip_count", 0), obj.optInt("total_fare", 0), obj.optInt("card_fare", 0), obj.optInt("cash_fare", 0), obj.optInt("expense", 0)) }; dailyMap = map } catch (e: Exception) { dailyMap = emptyMap() }; isLoading = false } }
    fun loadDayTrips(date: String) { scope.launch { isLoadingTrips = true; try { val response = withContext(Dispatchers.IO) { val conn = (URL("$SERVER_URL/api/trips/$userId?date=$date&limit=50&dayStart=$monthDayStart").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }; conn.inputStream.bufferedReader().readText() }; val arr = JSONArray(response); val list = mutableListOf<TripRecord>(); for (i in 0 until arr.length()) { val obj = arr.getJSONObject(i); val rawTime = obj.optString("started_at", ""); val formattedTime = try { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.getDefault()); sdf.timeZone = TimeZone.getTimeZone("UTC"); val d = sdf.parse(rawTime); val out = SimpleDateFormat("HH:mm", Locale.KOREA); out.timeZone = TimeZone.getTimeZone("Asia/Seoul"); out.format(d!!) } catch (e: Exception) { "" }; list.add(TripRecord(obj.getInt("id"), obj.optString("origin", ""), obj.optString("destination", "목적지 없음"), obj.optInt("fare", 0), obj.optString("platform", ""), formattedTime, date, obj.optString("payment_type", "auto"), "", date)) }; selectedTrips = list; try { val er = withContext(Dispatchers.IO) { val c = (URL("$SERVER_URL/api/expenses/$userId?date=$date&dayStart=$monthDayStart").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 30000 }; c.inputStream.bufferedReader().readText() }; val ea = JSONArray(er); var s = 0; for (i in 0 until ea.length()) s += ea.getJSONObject(i).optInt("amount", 0); dayExpense = s } catch (e: Exception) { dayExpense = 0 } } catch (e: Exception) { selectedTrips = emptyList(); dayExpense = 0 }; isLoadingTrips = false } }

    LaunchedEffect(yearMonth) { loadMonth(yearMonth); loadMonthExpense(yearMonth); selectedDate = null }
    val totalFare = dailyMap.values.sumOf { it.totalFare }; val totalTrips = dailyMap.values.sumOf { it.tripCount }
    val totalCard = dailyMap.values.sumOf { it.cardFare }; val totalCash = dailyMap.values.sumOf { it.cashFare }; val totalDayExpense = dailyMap.values.sumOf { it.expense }
    val parts = yearMonth.split("-"); val cal = Calendar.getInstance(); cal.set(parts[0].toInt(), parts[1].toInt() - 1, 1)
    val firstDayOfWeek = cal.get(Calendar.DAY_OF_WEEK) - 1; val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
    val today = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date())

    Column(modifier = Modifier.fillMaxSize().background(bg)) {
        // 월 헤더
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(36.dp).clickable { val c = Calendar.getInstance(); c.set(parts[0].toInt(), parts[1].toInt() - 1, 1); c.add(Calendar.MONTH, -1); yearMonth = SimpleDateFormat("yyyy-MM", Locale.KOREA).format(c.time) }, contentAlignment = Alignment.Center) { Text("\u25C0", fontSize = 16.sp, color = accent) }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(yearMonth.replace("-", "년 ") + "월", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                Text("${String.format("%,d", totalFare)}원 \u00B7 ${totalTrips}콜", fontSize = 12.sp, color = muted)
            }
            Box(modifier = Modifier.size(36.dp).clickable { val c = Calendar.getInstance(); c.set(parts[0].toInt(), parts[1].toInt() - 1, 1); c.add(Calendar.MONTH, 1); yearMonth = SimpleDateFormat("yyyy-MM", Locale.KOREA).format(c.time) }, contentAlignment = Alignment.Center) { Text("\u25B6", fontSize = 16.sp, color = accent) }
        }
        /* [2026-11-16] 가계부 앱처럼 수입·지출·합계를 머리에 한 줄로.
         *  대표 지시: "지출 화면 우리것도 이렇게 깔끔하게 하자."
         *  달력을 보기 전에 이번 달이 어땠는지가 세 숫자로 끝나야 한다.
         *  색은 가계부 관례를 따른다 — 수입 파랑, 지출 빨강, 남은 돈 흰색. */
        Row(modifier = Modifier.fillMaxWidth().background(card).padding(vertical = 10.dp)) {
            /* [2026-11-17] 현금은 칸을 새로 만들지 않고 수입 밑에 붙인다.
             *  칸을 넷으로 쪼개면 한 칸 폭이 좁아져 여섯 자리가 잘린다.
             *  그리고 현금은 수입과 나란한 항목이 아니라 **수입의 일부**다 — 밑에 붙는 게 맞다. */
            @Composable fun Sum(label: String, value: Int, color: Color, sub: String? = null) {
                Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, fontSize = 11.sp, color = muted)
                    Text(String.format("%,d", value), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = color)
                    if (sub != null) Text(sub, fontSize = 10.sp, color = Color(0xFFFBBF24), fontWeight = FontWeight.Bold)
                }
            }
            Sum("수입", totalFare, Color(0xFF60A5FA),
                if (totalCash > 0) "현금 ${String.format("%,d", totalCash)}" else null)
            Sum("지출", totalDayExpense, red)
            Sum("합계", totalFare - totalDayExpense, AppTheme.text)
        }
        if (isLoading) { Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = accent) }; return@Column }
        if (showLpgSheet) {
            LpgSettlementDialog(liters = monthLpgLiters, receipt = monthLpgAmount,
                onDismiss = { showLpgSheet = false; lpgSheetTick++ })
        }
        /* ★★ [2026-11-24 제보] "월별 달력 마지막 주가 잘려 보인다."
         *  달력 칸 계산은 맞다(rows = ceil((firstDayOfWeek + daysInMonth) / 7)).
         *  잘리는 건 **아래 여백이 없어서**다 — 날짜를 안 고른 달에는 달력 바로 밑에서
         *  내용이 끝나는데, 그 자리를 하단 탭바가 덮는다. 그래서 마지막 줄만 안 보인다.
         *  스크롤은 내용 끝까지만 가므로 아무리 밀어도 안 나온다.
         *  탭바 높이만큼 아래를 비워 둔다. */
        Column(modifier = Modifier.fillMaxSize().verticalScroll(listScroll).padding(horizontal = 10.dp)) {
            // 월 정산 요약 카드
            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(12.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${yearMonth.replace("-", "년 ")}월 정산", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                    Spacer(Modifier.height(2.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("총매출 (${totalTrips}콜)", fontSize = 12.sp, color = muted)
                        Text("${String.format("%,d", totalFare)}원", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = green)
                    }
                    // [v19] 카드/현금/지출 분해 (일별처럼)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("💳 카드/플랫폼", fontSize = 12.sp, color = muted)
                        Text("${String.format("%,d", totalCard)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF60A5FA))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("💵 현금", fontSize = 12.sp, color = muted)
                        Text("${String.format("%,d", totalCash)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24))
                    }
                    if (totalDayExpense > 0) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("🧾 지출", fontSize = 12.sp, color = muted)
                            Text("-${String.format("%,d", totalDayExpense)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = red)
                        }
                    }
                    if (monthLpgAmount > 0) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("LPG (${String.format("%.1f", monthLpgLiters)}L)", fontSize = 12.sp, color = muted)
                            Text("-${String.format("%,d", monthLpgAmount)}원", fontSize = 13.sp, color = red)
                        }
                        /* [2026-11-17] LPG 정산은 한 화면으로 모았다(LpgSettlement.kt).
                         *  진입점은 설정 메뉴가 아니라 **금액을 보는 이 자리**다.
                         *  기사 유형(도급·월급제·개인·조합)에 따라 필요한 칸만 뜬다 —
                         *  모두에게 같은 칸을 보여주던 게 이 기능이 묻힌 이유였다. */
                        val lpgRes = com.callradar.app.screen.LpgSettle.compute(ctx, monthLpgLiters, monthLpgAmount)
                        Row(modifier = Modifier.fillMaxWidth().clickable { showLpgSheet = true }.padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("LPG 정산 (${lpgRes.payer.label})", fontSize = 12.sp, color = muted)
                            Text(if (lpgRes.discount > 0 || lpgRes.refund > 0 || lpgRes.payer == LpgPayer.SALARY) "고치기  ✏️" else "눌러서 맞추기  ✏️",
                                fontSize = 12.sp, fontWeight = FontWeight.Bold, color = accent)
                        }
                        if (lpgRes.payer == LpgPayer.SALARY) {
                            Text("가스는 회사 부담 — 내 부담에 넣지 않습니다", fontSize = 11.sp, color = green)
                        } else if (lpgRes.discount > 0 || lpgRes.refund > 0) {
                            if (lpgRes.discount > 0) Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("회사 할인", fontSize = 11.sp, color = muted)
                                Text("+${String.format("%,d", lpgRes.discount)}원", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = green)
                            }
                            if (lpgRes.refund > 0) Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(if (lpgRes.payer == LpgPayer.PERSONAL) "유가보조금" else "환급 / 보조금", fontSize = 11.sp, color = muted)
                                Text("+${String.format("%,d", lpgRes.refund)}원", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = green)
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("LPG 실부담", fontSize = 12.sp, color = AppTheme.text, fontWeight = FontWeight.Bold)
                                Text("-${String.format("%,d", lpgRes.net)}원", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = red)
                            }
                        }
                        // 부가세 환급 참고 (환급률 설정 시)
                        if (lpgRefundRate > 0) {
                            val refund = monthLpgAmount * lpgRefundRate / 100
                            HorizontalDivider(color = AppTheme.surface2, modifier = Modifier.padding(vertical = 2.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column {
                                    Text("💡 LPG 부가세 환급 예상", fontSize = 12.sp, color = green, fontWeight = FontWeight.Bold)
                                    Text("환급률 ${lpgRefundRate}% · 회사 지급 참고용", fontSize = 10.sp, color = muted)
                                }
                                Text("+${String.format("%,d", refund)}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = green)
                            }
                        } else {
                            Text("위 'LPG 정산'을 눌러 회사 할인·보조금을 넣으면 실부담이 계산됩니다", fontSize = 10.sp, color = muted)
                        }
                    }
                    /* ★★ [2026-12-02] **월별 정산에 사납금·명세서 공제·실수령을 넣는다.**
                     *
                     *  여태 이 표는 매출과 지출에서 끝났다. 도급 기사에게 그건 '남은 돈'이 아니다 —
                     *  사납금을 안 뺐기 때문이다. 홈에 실수령이 있긴 하지만 홈은 **이번 달만** 본다.
                     *  지난달이 궁금해 월별로 넘어오면 정작 제일 중요한 숫자가 없었다.
                     *
                     *  ★ 홈과 다른 점이 하나 있다. 홈의 연료비는 '하루 연료비 × 일수' 추정이고
                     *    여기는 **그 달 실제 영수증 합계**를 쓴다. 지난달은 이미 끝난 달이라
                     *    추정할 이유가 없다. (2026-11 실측: 추정 660,525원 / 실제 1,532,445원 —
                     *    87만원이 벌어졌다. 추정이 틀린 건 10월 가스 기록이 비어서다.)
                     *
                     *  ★ 기본은 접어 둔다. 접힌 줄엔 결과 한 줄만, 펼치면 그 숫자가 어떻게 나왔는지.
                     *    대표: "접기 기능을 해도 되지 않을까 그럴 때는." */
                    if (monthDriverType == "corporate" && totalFare > 0) {
                        var payOpen by remember(yearMonth) { mutableStateOf(false) }
                        val dailySanap = monthPrefs.getInt("daily_sanap", 0)
                        val fullDays   = monthPrefs.getInt("work_days", 25)
                        val leave      = monthPrefs.getInt("annual_leave", 0)
                        val cashToCo   = monthPrefs.getBoolean("cash_to_company", false)
                        val workedDays = dailyMap.values.count { it.totalFare > 0 }
                        val sanapDays  = (fullDays - leave).coerceAtLeast(0)
                        /* 사납금은 만근일까지만 — 26일째부터는 더 안 낸다(그 날 매출은 기사 몫).
                         *  일한 날이 만근에 못 미치면 그만큼만 센다(월초에 과다 마이너스 방지). */
                        val billDays   = if (workedDays > 0) workedDays.coerceAtMost(sanapDays) else 0
                        val sanapTotal = dailySanap * billDays
                        val lpgNet     = if (monthLpgAmount > 0)
                            com.callradar.app.screen.LpgSettle.compute(ctx, monthLpgLiters, monthLpgAmount).net else 0
                        val otherExp   = (totalDayExpense - monthLpgAmount).coerceAtLeast(0)
                        val companyRev = if (cashToCo) totalFare else totalCard
                        val paid       = companyRev - sanapTotal - lpgNet - otherExp
                        /* 명세서 공제. 도급은 **기본급만** 명목(실수령 0 기여)이고,
                         *  4대보험·조합비·기타공제는 실제로 빠진다. 홈과 같은 규칙이다
                         *  (2026-10 명세서: 공제계 868,307 은 통장에서 실제로 나간 돈). */
                        val payZero = monthPrefs.getBoolean("pay_zero_net", false)
                        val pb = if (payZero) 0 else monthPrefs.getInt("pay_base", 0)
                        val pi = monthPrefs.getInt("pay_insurance", 0)
                        val pu = monthPrefs.getInt("pay_union", 0)
                        val po = monthPrefs.getInt("pay_other_deduct", 0)
                        val hasSlip  = (pb + pi + pu + po) > 0
                        val takeHome = paid + (if (cashToCo) 0 else totalCash) + pb - pi - pu - po

                        HorizontalDivider(color = AppTheme.surface2, modifier = Modifier.padding(vertical = 4.dp))
                        Row(modifier = Modifier.fillMaxWidth().clickable { payOpen = !payOpen }.padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text(if (hasSlip) "예상 실수령" else "예상 실수령 (명세서 전)", fontSize = 12.sp, color = muted)
                                if (dailySanap <= 0) Text("사납금을 넣으면 정확해집니다", fontSize = 10.sp, color = accent)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${String.format("%,d", takeHome)}원", fontSize = 17.sp, fontWeight = FontWeight.Bold,
                                    color = if (takeHome >= 0) green else red)
                                Text(if (payOpen) "  ▴" else "  ▾", fontSize = 13.sp, color = muted)
                            }
                        }
                        if (payOpen) {
                            @Composable fun L(label: String, value: Int, sign: String, color: Color, small: Boolean = false) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(label, fontSize = if (small) 11.sp else 12.sp, color = muted)
                                    Text("$sign${String.format("%,d", value)}원", fontSize = if (small) 12.sp else 13.sp,
                                        fontWeight = FontWeight.Bold, color = color)
                                }
                            }
                            L(if (cashToCo) "총매출" else "카드/플랫폼 매출", companyRev, "", Color(0xFF60A5FA))
                            L("사납금 (${String.format("%,d", dailySanap)} × ${billDays}일)", sanapTotal, "-", red)
                            if (lpgNet > 0) L("LPG 실부담", lpgNet, "-", red)
                            if (otherExp > 0) L("그 밖의 지출", otherExp, "-", red)
                            HorizontalDivider(color = AppTheme.surface2, modifier = Modifier.padding(vertical = 2.dp))
                            L("회사 지급액", paid, "", AppTheme.text)
                            if (!cashToCo && totalCash > 0) L("현금 (내 몫)", totalCash, "+", Color(0xFFFBBF24))
                            if (hasSlip) {
                                if (pb > 0) L("기본급", pb, "+", green, true)
                                if (pi > 0) L("4대보험", pi, "-", red, true)
                                if (pu > 0) L("조합비", pu, "-", red, true)
                                if (po > 0) L("기타공제", po, "-", red, true)
                            } else if (!payZero) {
                                Text("설정 > 급여에 명세서를 넣으면 4대보험·조합비까지 빼고 보여줍니다",
                                    fontSize = 10.sp, color = accent)
                            }
                            HorizontalDivider(color = AppTheme.surface2, modifier = Modifier.padding(vertical = 2.dp))
                            L("예상 실수령", takeHome, "", if (takeHome >= 0) green else red)
                            if (workedDays > billDays) Text(
                                "사납금은 만근 ${sanapDays}일까지만 셉니다 — ${workedDays}일 일하셨습니다",
                                fontSize = 10.sp, color = muted)
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth()) { listOf("일","월","화","수","목","금","토").forEachIndexed { i, d -> Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) { Text(d, fontSize = 11.sp, color = if (i == 0) Color(0xFFEF4444) else if (i == 6) Color(0xFF60A5FA) else muted, fontWeight = FontWeight.Bold) } } }
            Spacer(Modifier.height(4.dp))
            val totalCells = firstDayOfWeek + daysInMonth; val rows = (totalCells + 6) / 7
            for (row in 0 until rows) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    for (col in 0 until 7) {
                        val cellIndex = row * 7 + col; val day = cellIndex - firstDayOfWeek + 1
                        if (day < 1 || day > daysInMonth) { Box(modifier = Modifier.weight(1f).aspectRatio(0.68f)) }
                        else {
                            val dateStr = "$yearMonth-${day.toString().padStart(2, '0')}"; val dayData = dailyMap[dateStr]; val isSelected = selectedDate == dateStr; val isToday = dateStr == today
                            val hasData = dayData != null && (dayData.totalFare > 0 || dayData.expense > 0)
                            Box(modifier = Modifier.weight(1f).aspectRatio(0.68f).padding(1.dp).background(if (isSelected) accent else if (hasData) AppTheme.surface2 else Color.Transparent, RoundedCornerShape(6.dp)).border(0.7.dp, AppTheme.surface2, RoundedCornerShape(6.dp)).clickable { selectedDate = dateStr; loadDayTrips(dateStr) }, contentAlignment = Alignment.Center) {
                                /* [2026-11-17] 칸은 두 줄이다 — 총매출과 현금.
                                 *  어제 세 줄(수입·지출·합계)로 했다가 두 가지가 걸렸다.
                                 *   ① 칸이 좁아 셋째 줄이 잘렸다. 여섯 자리 금액을 세 줄 넣을 폭이 아니다.
                                 *   ② 합계가 오해를 부른다. 매출에서 지출만 뺀 값이라
                                 *      **도급 기사에게는 '남은 돈'이 아니다** — 사납금을 안 뺐다.
                                 *      진짜 남은 돈은 일일정산이 센다. 같은 화면의 두 숫자가 다른 말을 하면 안 된다.
                                 *  대표: "지출이 표기가 안 돼야 되고... 현금 매출 별도로 해야 되지 않을까?"
                                 *  달력을 훑을 때 묻는 건 둘이다 — 사납금 채웠나(총매출), 내 손에 얼마냐(현금).
                                 *  지출은 간헐적이고(주유한 날만) 지출 탭과 월 요약에 이미 있다.
                                 *  두 줄로 줄인 덕에 글자를 9sp → 10.5sp 로 키웠다. 이제 안 잘린다.
                                 *  색: 총매출 파랑 · 현금 노랑(앱 다른 곳에서 쓰는 현금 색 그대로). */
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("$day", fontSize = 10.sp, fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal, color = if (isSelected) Color.Black else if (isToday) accent else if (col == 0) Color(0xFFEF4444) else if (col == 6) Color(0xFF60A5FA) else AppTheme.text)
                                    if (dayData != null && dayData.totalFare > 0) {
                                        Text(String.format("%,d", dayData.totalFare), fontSize = 10.5.sp, color = if (isSelected) Color.Black else Color(0xFF60A5FA), fontWeight = FontWeight.Bold, maxLines = 1)
                                    }
                                    if (dayData != null && dayData.cashFare > 0) {
                                        Text(String.format("%,d", dayData.cashFare), fontSize = 10.5.sp, color = if (isSelected) Color(0xFF78350F) else Color(0xFFFBBF24), fontWeight = FontWeight.Bold, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (selectedDate != null) {
                Spacer(Modifier.height(12.dp)); HorizontalDivider(color = AppTheme.surface2); Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("${selectedDate} 운행기록", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                    /* [2026-11-28 대표 지적] "기록을 누르면 카메라 아이콘이 두 개야. 큰 의미가 없는데 중복"
                     *  맞다. 같은 shareDayRecordsImage 를 부르는 버튼이 이 화면에 둘 있었다.
                     *  위쪽 것은 '금액 포함' 체크박스까지 있는 완전판이고 이건 그 축소판이었다.
                     *  버튼이 둘이면 기사는 어느 쪽이 무엇인지 매번 고민한다 — 하나만 남긴다. */
                }
                // [v19] 그날 수입·지출·순수익 요약 (마감 관리용)
                run {
                    val dayIncome = selectedTrips.sumOf { it.fare + it.promo + it.toll /* 팁은 별개 소득(2026-08-23 결정) — 서버 합계와 맞춘다 */ }
                    val dayCash = selectedTrips.filter { it.paymentType == "cash" }.sumOf { it.fare + it.promo + it.toll /* 팁은 별개 소득(2026-08-23 결정) — 서버 합계와 맞춘다 */ }
                    val dayCard = dayIncome - dayCash
                    val dayNet = dayIncome - dayExpense
                    Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(10.dp)) {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                            // [중복 제거 합의] '수입'은 홈·내역에 이미 있음 → 여기선 지출·순수익만 (요청 반영)
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("지출", fontSize = 10.sp, color = muted); Text("${String.format("%,d", dayExpense)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = red) }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("순수익", fontSize = 10.sp, color = muted); Text("${String.format("%,d", dayNet)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (dayNet >= 0) accent else red) }
                            }
                            Spacer(Modifier.height(8.dp)); HorizontalDivider(color = card); Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("💳 카드/플랫폼", fontSize = 10.sp, color = muted); Text("${String.format("%,d", dayCard)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF60A5FA)) }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("💵 현금", fontSize = 10.sp, color = muted); Text("${String.format("%,d", dayCash)}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24)) }
                            }
                        }
                    }
                }
                if (isLoadingTrips) { Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = accent, modifier = Modifier.size(20.dp)) } }
                else if (selectedTrips.isEmpty()) { Text("운행 기록 없음", fontSize = 12.sp, color = muted, modifier = Modifier.padding(vertical = 8.dp)) }
                else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        selectedTrips.forEach { trip ->
                            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (trip.origin.isNotEmpty()) { Text(trip.origin.take(6), fontSize = 11.sp, color = muted, maxLines = 1); Text(" \u2192 ", fontSize = 11.sp, color = muted) }
                                            Text(trip.destination.take(12), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = AppTheme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        val payLabel = when (trip.paymentType) { "card" -> "\uD83D\uDCB3"; "cash" -> "\uD83D\uDCB5"; else -> "" }
                                        Text("${trip.platform} $payLabel \u00B7 ${trip.time}", fontSize = 10.sp, color = accent)
                                    }
                                    Text(if (trip.fare > 0) "${String.format("%,d", trip.fare)}원" else "-", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (trip.fare > 0) green else muted)
                                }
                            }
                        }
                    }
                }
            }
            /* ★★ [2026-11-24 제보] "월별 달력 마지막 주가 잘려 보인다."
             *
             *  11/17 에 같은 제보를 받고 아래 여백을 넣었는데, **if (selectedDate != null) 안에
             *  넣었다.** 그래서 날짜를 고른 뒤에만 여백이 생겼고, 달력만 보고 있으면
             *  마지막 줄(29·30·31일)이 그대로 내비게이션 바 밑에 깔렸다.
             *  고친 줄 알았던 버그가 조건 하나 때문에 절반만 고쳐져 있었다.
             *
             *  여백을 블록 밖으로 뺀다 — 날짜를 골랐든 안 골랐든 바닥은 항상 비운다.
             *  제스처 바 높이가 기기마다 다르므로 숫자로 때우지 않고 navigationBarsPadding 을 쓴다. */
            Spacer(Modifier.height(24.dp))
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}
