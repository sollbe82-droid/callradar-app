package com.callradar.app.screen

/* ─────────────────────────────────────────────────────────────
 *  호출료 입력 팝업  [2026-11-24]
 *
 *  우버 호출료는 **요금 입력 화면에 안 나온다.** 우버가 나중에 정산에 얹기 때문이다.
 *  실측(대표 전표 대조 11/22~23): 하루 33,000원 — 매출의 약 6%가 그렇게 비었다.
 *
 *  그래서 접근성이 배차 화면 배지(`🚨 호출료 콜 🚨`)를 보면 그 운행에 '호출료대기'만 찍어둔다.
 *  금액은 모르니 비워둔다 — **추측하지 않는다.** 11/17 에 추측 규칙이 139,800원을 지웠다.
 *
 *  [왜 퇴근할 때 묻는가]
 *   · 콜 받을 때: 운전 시작하는 순간이다. 아직 넣을 금액도 없다.
 *   · 운행 끝나고 바로: 우버는 이어타기가 된다 — **다음 손님이 이미 타 있다.** 운전 중에 팝업이 뜬다.
 *   · 퇴근할 때: 방해가 없고, 그때가 기사가 우버 수입 화면·전표를 보는 시점이다.
 *   운행이 끝날 때마다 상태바에 소리 없이 한 줄만 남긴다(NaviIntentReceiver.notifyCallFeePending).
 *   눌러도 되고 안 눌러도 된다 — 안 누르면 여기서 한 번에 묻는다.
 *   그래서 "나중에 입력하기" 버튼이 따로 필요 없다. **안 넣는 게 곧 나중이다.**
 *
 *  [어제 것도 보여준다]
 *   지금 0원 기록이 한 달째 안 채워지고 있다. 한 번 놓치면 영영 안 채운다.
 *   그래서 최근 10일 중 비어 있는 것을 전부 모아 보여준다(날짜를 함께 적는다).
 * ───────────────────────────────────────────────────────────── */

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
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
import java.util.Locale
import java.util.TimeZone

/** 대기 중인 호출료 한 건. */
data class CallFeeItem(
    val tripId: Int,
    val origin: String,
    val destination: String,
    val fare: Int,
    val timeLabel: String,
    val dateLabel: String
)

private val SERVER_URL: String get() = com.callradar.app.Endpoint.base

private fun authConn(url: String, method: String): HttpURLConnection =
    (URL(url).openConnection().apply {
        com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
        connectTimeout = 8000; readTimeout = 15000
    } as HttpURLConnection).apply { requestMethod = method }

/* 비어 있는 호출료를 세어만 본다. 퇴근 버튼을 누른 순간 팝업을 띄울지 결정하는 데 쓴다.
 *  실패하면 0 을 돌려준다 — 서버가 느리다고 퇴근이 막히면 안 된다(콜드스타트 2~5분). */
suspend fun fetchCallFeePending(context: Context): Pair<List<CallFeeItem>, List<Int>> =
    withContext(Dispatchers.IO) {
        try {
            val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val userId = prefs.getString("user_id", null) ?: return@withContext Pair(emptyList(), emptyList())
            val txt = authConn("$SERVER_URL/api/callfee/pending/$userId?days=10", "GET")
                .inputStream.bufferedReader().readText()
            parsePendingJson(txt)
        } catch (e: Exception) { Pair(emptyList(), emptyList()) }
    }

/* 호출료·통행료 대기 목록은 응답 모양이 같다 — 파싱을 한 곳에 둔다.
 *  (따로 두면 한쪽만 고치는 사고가 난다. 11/26 전표 파서에서 이미 한 번 겪었다.) */
private fun parsePendingJson(txt: String): Pair<List<CallFeeItem>, List<Int>> {
    return try {
            val o = JSONObject(txt)
            val arr = o.optJSONArray("trips") ?: JSONArray()
            val inFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.KOREA)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
            val hm = SimpleDateFormat("HH:mm", Locale.KOREA)
                .apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
            val md = SimpleDateFormat("M/d", Locale.KOREA)
                .apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
                .apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date())
            val items = ArrayList<CallFeeItem>()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val startedRaw = t.optString("started_at", "")
                var time = ""; var date = ""
                try {
                    val d = inFmt.parse(startedRaw.take(19))
                    if (d != null) { time = hm.format(d); date = md.format(d) }
                } catch (e: Exception) {}
                val bdate = t.optString("business_date", "").take(10)
                items.add(CallFeeItem(
                    tripId = t.optInt("id", 0),
                    origin = t.optString("origin", "").ifBlank { "출발지 미상" },
                    destination = t.optString("destination", "").ifBlank { "도착지 미상" },
                    fare = t.optInt("fare", 0),
                    timeLabel = time,
                    // 오늘 것은 날짜를 안 적는다 — 줄이 길어지면 눌러야 할 칸이 밀린다.
                    dateLabel = if (bdate == today || bdate.isBlank()) "" else date
                ))
            }
            val common = ArrayList<Int>()
            o.optJSONArray("common")?.let { c -> for (i in 0 until c.length()) common.add(c.optInt(i)) }
            Pair(items.filter { it.tripId > 0 }, common)
    } catch (e: Exception) { Pair(emptyList(), emptyList()) }
}

/* [통행료 대기] 호출료와 같은 모양이라 파서를 나눠 쓴다. 다른 건 주소(toll-pending)뿐이다.
 *  실패하면 빈 목록 — 서버가 느리다고 퇴근이 막히면 안 된다. */
suspend fun fetchTollPending(context: Context): Pair<List<CallFeeItem>, List<Int>> =
    withContext(Dispatchers.IO) {
        try {
            val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val userId = prefs.getString("user_id", null) ?: return@withContext Pair(emptyList(), emptyList())
            val txt = authConn("$SERVER_URL/api/callfee/toll-pending/$userId?days=10", "GET")
                .inputStream.bufferedReader().readText()
            parsePendingJson(txt)
        } catch (e: Exception) { Pair(emptyList(), emptyList()) }
    }

@Composable
fun CallFeeDialog(
    items: List<CallFeeItem>,
    common: List<Int>,
    /* ★★ [2026-11-24] 주유 한 칸을 같은 팝업에 얹는다.
     *  실측(서버): 752명 중 **유류비를 한 번이라도 넣은 기사가 17명**. 2.3%다.
     *  매출은 자동으로 들어오는데 지출만 손입력이라 아무도 안 쓴다.
     *  그래서 순수익이 늘 실제보다 높게 나온다 — 앱의 핵심 숫자가 틀려 있다.
     *
     *  새 화면을 만들지 않는다. 하루 한 번 기사가 멈추는 자리는 **퇴근할 때 하나뿐**이고,
     *  그 자리는 이미 이 팝업이 쓰고 있다. 화면을 늘리면 그만큼 안 보게 된다.
     *  비워두고 넘겨도 된다 — 안 넣는 게 '오늘 주유 안 함'과 같은 뜻이 되지 않게
     *  [안 함] 버튼을 따로 둔다(그래야 내일 또 묻지 않는다). */
    askFuel: Boolean = false,
    /* ★★ [2026-11-27] 통행료도 같은 팝업에서 묻는다.
     *  실측(대표 전표 11/27): 공항 두 건에서 13,200원·12,200원이 빠졌다.
     *  한 건은 앱이 알고 상태바 알림까지 띄웠지만 **운전 중이라 못 봤고**,
     *  한 건은 조건이 '공항행'만 봐서 감지조차 안 됐다(조건은 양방향으로 고쳤다).
     *  알림은 그 순간 한 번뿐이지만 퇴근은 매일 지나간다 — 여기서 한 번 더 막는다.
     *
     *  ★ 통행료를 순수익에서 빼지 않는다(2026-11-27 대표 결정, 기존 동작과 같다).
     *    기사가 먼저 내지만 돌려받는 돈이기 때문이다 — 우버는 정산에 상환해서 얹고,
     *    법인은 급여에 포함해 돌려준다. 매출(fare+promo+toll)에 더하고 경비에서 또 빼면
     *    **같은 돈을 두 번 세는 것**이다. 예전에 지출로 자동 등록하던 것을
     *    purge-auto-toll 로 걷어낸 이유가 그것이다.
     *    그래서 여기서는 숫자를 맞추기만 하고(전표와 일치), 표기는 따로 둔다. */
    tollItems: List<CallFeeItem> = emptyList(),
    tollCommon: List<Int> = emptyList(),
    onDone: () -> Unit
) {
    val context = LocalContextCompat()
    val scope = rememberCoroutineScope()
    // tripId -> 입력된 금액 문자열
    val amounts = remember { mutableStateMapOf<Int, String>() }
    var sending by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(items.firstOrNull()?.tripId ?: 0) }
    var fuel by remember { mutableStateOf("") }
    var fuelSkipped by remember { mutableStateOf(false) }
    val tollAmounts = remember { mutableStateMapOf<Int, String>() }
    val tollSkipped = remember { mutableStateListOf<Int>() }
    var tollFocused by remember { mutableStateOf(tollItems.firstOrNull()?.tripId ?: 0) }

    /* 자주 쓰는 금액 칩. 서버가 이 기사의 실제 최빈값을 주면 그걸 쓰고,
     *  기록이 아직 없으면 대표 실측값(3,000·5,000·10,000)을 기본으로 쓴다. */
    val chips = if (common.isNotEmpty()) common else listOf(3000, 5000, 10000)

    AlertDialog(
        onDismissRequest = { if (!sending) onDone() },
        title = {
            Column {
                Text(when {
                        items.isEmpty() && tollItems.isEmpty() -> "🚕 오늘 마무리"
                        items.isEmpty() -> "🛣️ 통행료 ${tollItems.size}건이 비어 있어요"
                        tollItems.isEmpty() -> "🚕 호출료 ${items.size}건이 비어 있어요"
                        else -> "🚕 호출료 ${items.size}건 · 통행료 ${tollItems.size}건"
                    },
                    color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Spacer(Modifier.height(4.dp))
                Text(if (items.isEmpty()) "한 줄만 채우면 오늘 숫자가 맞습니다."
                     else "우버는 호출료를 요금 화면에 안 띄웁니다. 금액만 넣으면 전표와 맞습니다.",
                    color = AppTheme.muted, fontSize = 12.sp)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                items.forEach { it0 ->
                    Column(Modifier.padding(vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    (if (it0.dateLabel.isNotBlank()) "${it0.dateLabel} " else "") +
                                        "${it0.timeLabel}  ${it0.origin} → ${it0.destination}",
                                    color = AppTheme.text, fontSize = 13.sp
                                )
                                Text("요금 ${String.format("%,d", it0.fare)}원",
                                    color = AppTheme.muted, fontSize = 11.sp)
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedTextField(
                                value = amounts[it0.tripId] ?: "",
                                onValueChange = { v ->
                                    amounts[it0.tripId] = v.filter { c -> c.isDigit() }.take(6)
                                    focused = it0.tripId
                                },
                                placeholder = { Text("원", color = AppTheme.muted, fontSize = 12.sp) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(104.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("자주 쓰는 금액", color = AppTheme.muted, fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                /* 칩은 **마지막으로 만진 칸**에 들어간다. 대표 실측으로 어제 11건 중 9건이 3,000원이었다.
                 *  칩이 없으면 같은 숫자를 열한 번 치게 된다 — 그러면 안 채운다. */
                Row {
                    chips.forEach { amt ->
                        AssistChip(
                            onClick = { if (focused > 0) amounts[focused] = amt.toString() },
                            label = { Text(String.format("%,d", amt), fontSize = 12.sp) },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.padding(end = 6.dp)
                        )
                    }
                }
                if (tollItems.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(color = AppTheme.surface2)
                    Spacer(Modifier.height(10.dp))
                    Text("\uD83D\uDEE3\uFE0F 통행료가 안 잡힌 운행", color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text("유료도로를 지난 운행인데 0원입니다. 순수익에서 빼지 않고 따로 보여드립니다.",
                        color = AppTheme.muted, fontSize = 11.sp, lineHeight = 14.sp)
                    tollItems.forEach { it0 ->
                        Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    (if (it0.dateLabel.isNotBlank()) "${it0.dateLabel} " else "") +
                                        "${it0.timeLabel}  ${it0.origin} \u2192 ${it0.destination}",
                                    color = AppTheme.text, fontSize = 13.sp
                                )
                                Text("요금 ${String.format("%,d", it0.fare)}원",
                                    color = AppTheme.muted, fontSize = 11.sp)
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedTextField(
                                value = tollAmounts[it0.tripId] ?: "",
                                onValueChange = { v ->
                                    tollAmounts[it0.tripId] = v.filter { c -> c.isDigit() }.take(6)
                                    tollFocused = it0.tripId
                                },
                                placeholder = { Text("원", color = AppTheme.muted, fontSize = 12.sp) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(104.dp)
                            )
                        }
                        /* ★ [없음] 이 있어야 범위를 넓힐 수 있다.
                         *  서울 밖 장거리를 다 물으면 국도로만 간 건 오탐이 된다.
                         *  오탐이 쌓이면 진짜 누락 때도 안 보게 된다(11/19 교훈).
                         *  한 번 누르면 그 건은 대기에서 빠지고 다시 안 묻는다. */
                        TextButton(
                            onClick = {
                                if (tollSkipped.contains(it0.tripId)) tollSkipped.remove(it0.tripId)
                                else { tollSkipped.add(it0.tripId); tollAmounts.remove(it0.tripId) }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text(if (tollSkipped.contains(it0.tripId)) "\u2713 통행료 없음" else "통행료 없음",
                                color = if (tollSkipped.contains(it0.tripId)) AppTheme.green else AppTheme.muted,
                                fontSize = 11.sp)
                        }
                    }
                    /* 칩은 **이 기사가 실제로 넣은 통행료**의 최빈값만 쓴다.
                     *  기본 칩을 박지 않는다 \u2014 대표 실측(11/27): "길이 막혀 우회해서 다른 도로 타서 그래."
                     *  같은 공항 운행인데 13,200원과 12,200원이었다. 고정값은 둘 다 틀린다. */
                    if (tollCommon.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("자주 쓰는 금액", color = AppTheme.muted, fontSize = 11.sp)
                        Spacer(Modifier.height(4.dp))
                        Row {
                            tollCommon.forEach { amt ->
                                AssistChip(
                                    onClick = { if (tollFocused > 0) tollAmounts[tollFocused] = amt.toString() },
                                    label = { Text(String.format("%,d", amt), fontSize = 12.sp) },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.padding(end = 6.dp)
                                )
                            }
                        }
                    }
                }
                /* ★★ [2026-11-25 대표 지적] "전표를 앱에 찍는 게 메인 화면에 있어야 되는데 안 보여."
                 *  맞는 말이다 — 지금은 더보기 메뉴 한참 아래에 묻혀 있다.
                 *  그런데 전표는 **퇴근할 때 뽑는 종이**다. 기사가 미터기 앞에 앉아 있는 그 순간이
                 *  유일하게 찍을 수 있는 때고, 이 팝업이 바로 그 자리에 뜬다. 여기 둔다.
                 *  (전표 한 장이면 통행료·호출료가 한꺼번에 맞으므로, 위 칸들을 안 채워도 된다.) */
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = AppTheme.surface2)
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .background(AppTheme.surface2, RoundedCornerShape(10.dp))
                        .clickable { try { com.callradar.app.MeterReceiptActivity.start(context) } catch (e: Exception) {} }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("🧾", fontSize = 16.sp)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text("전표 한 장으로 다 맞추기", color = AppTheme.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text("미터기 '당일상세거래내역'을 찍으면 통행료·호출료가 한꺼번에 들어갑니다",
                            color = AppTheme.muted, fontSize = 10.sp, lineHeight = 13.sp)
                    }
                    Text("›", fontSize = 18.sp, color = AppTheme.accent)
                }
                if (askFuel) {
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(color = AppTheme.surface2)
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("⛽ 오늘 주유하셨나요?", color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text(if (fuelSkipped) "안 하신 걸로 두겠습니다" else "넣으면 순수익이 맞습니다",
                                color = AppTheme.muted, fontSize = 11.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(
                            value = fuel,
                            onValueChange = { v -> fuel = v.filter { c -> c.isDigit() }.take(7); fuelSkipped = false },
                            placeholder = { Text("원", color = AppTheme.muted, fontSize = 12.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(104.dp)
                        )
                    }
                    TextButton(onClick = { fuel = ""; fuelSkipped = true }) {
                        Text(if (fuelSkipped) "✓ 오늘 주유 안 함" else "오늘 주유 안 함",
                            color = if (fuelSkipped) AppTheme.green else AppTheme.muted, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            val filled = items.count { (amounts[it.tripId]?.toIntOrNull() ?: 0) > 0 }
            val tollFilled = tollItems.count { (tollAmounts[it.tripId]?.toIntOrNull() ?: 0) > 0 }
            val tollSkipCnt = tollSkipped.size
            val fuelAmt = fuel.toIntOrNull() ?: 0
            TextButton(
                enabled = !sending && (filled > 0 || tollFilled > 0 || tollSkipCnt > 0 || fuelAmt > 0 || fuelSkipped),
                onClick = {
                    sending = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            if (filled > 0) submitCallFees(context, items, amounts)
                            if (tollFilled > 0) submitTolls(context, tollItems, tollAmounts)
                            if (tollSkipCnt > 0) submitTollSkip(context, tollSkipped.toList())
                            if (fuelAmt > 0) submitFuel(context, fuelAmt)
                        }
                        // 안 함을 눌렀거나 넣었거나 — 오늘은 더 묻지 않는다.
                        if (fuelAmt > 0 || fuelSkipped) markFuelAsked(context)
                        sending = false
                        onDone()
                    }
                }
            ) {
                val cnt = filled + tollFilled + tollSkipCnt
                val label = when {
                    sending -> "저장 중…"
                    cnt > 0 && fuelAmt > 0 -> "${cnt}건 + 주유 저장"
                    cnt > 0 -> "${cnt}건 저장"
                    fuelAmt > 0 -> "주유 저장"
                    else -> "확인"
                }
                Text(label, color = AppTheme.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            // 비워두고 나가도 된다 — 다음에 퇴근할 때 다시 묻고, 홈에도 한 줄 남는다.
            TextButton(enabled = !sending, onClick = onDone) { Text("나중에", color = AppTheme.muted) }
        },
        containerColor = AppTheme.card
    )
}

/* 한 번에 보낸다. 한 건씩 PUT 하면 퇴근할 때 네 번 왕복하고, 콜드스타트가 겹치면 기사가 기다린다. */
private fun submitCallFees(
    context: Context,
    items: List<CallFeeItem>,
    amounts: Map<Int, String>
): Boolean {
    return try {
        val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val userId = prefs.getString("user_id", null) ?: return false
        val arr = JSONArray()
        items.forEach { it0 ->
            val v = amounts[it0.tripId]?.toIntOrNull() ?: 0
            if (v > 0) arr.put(JSONObject().apply { put("trip_id", it0.tripId); put("amount", v) })
        }
        if (arr.length() == 0) return true
        val body = JSONObject().apply { put("user_id", userId); put("items", arr) }
        val conn = authConn("$SERVER_URL/api/callfee/fill", "POST").apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        conn.disconnect()
        code in 200..299
    } catch (e: Exception) { false }
}

/* '통행료 없음'으로 닫기. 금액은 건드리지 않고 대기 표시만 뗀다 — 매출도 순수익도 안 움직인다. */
private fun submitTollSkip(context: Context, tripIds: List<Int>): Boolean {
    return try {
        val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val userId = prefs.getString("user_id", null) ?: return false
        if (tripIds.isEmpty()) return true
        val arr = JSONArray(); tripIds.forEach { arr.put(it) }
        val body = JSONObject().apply { put("user_id", userId); put("trip_ids", arr) }
        val conn = authConn("$SERVER_URL/api/callfee/toll-skip", "POST").apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        conn.disconnect()
        code in 200..299
    } catch (e: Exception) { false }
}

/* 통행료 저장. 호출료와 주소만 다르다(toll-fill). 한 번에 보낸다. */
private fun submitTolls(
    context: Context,
    items: List<CallFeeItem>,
    amounts: Map<Int, String>
): Boolean {
    return try {
        val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val userId = prefs.getString("user_id", null) ?: return false
        val arr = JSONArray()
        items.forEach { it0 ->
            val v = amounts[it0.tripId]?.toIntOrNull() ?: 0
            if (v > 0) arr.put(JSONObject().apply { put("trip_id", it0.tripId); put("amount", v) })
        }
        if (arr.length() == 0) return true
        val body = JSONObject().apply { put("user_id", userId); put("items", arr) }
        val conn = authConn("$SERVER_URL/api/callfee/toll-fill", "POST").apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        conn.disconnect()
        code in 200..299
    } catch (e: Exception) { false }
}

@Composable
private fun LocalContextCompat(): Context = androidx.compose.ui.platform.LocalContext.current

/* ── 주유 한 칸 ──────────────────────────────────────────────
 *  지출 입력이 752명 중 17명뿐인 이유는 간단하다 — 손으로 적어야 해서다.
 *  여기서는 금액 하나만 받는다. 리터도 단가도 묻지 않는다.
 *  (리터 칸에 금액을 적는 사고가 이미 있었다. 안 묻는 칸에서는 그 사고가 안 난다.) */

private const val FUEL_ASKED_KEY = "fuel_asked_day"

/** 오늘 이미 물었나(또는 '안 함'을 눌렀나). KST 날짜로 센다. */
fun fuelAskedToday(context: Context): Boolean {
    return try {
        val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        prefs.getString(FUEL_ASKED_KEY, "") == todayKst()
    } catch (e: Exception) { true }   // 모르면 묻지 않는다 — 성가신 쪽보다 조용한 쪽으로 틀린다
}

private fun markFuelAsked(context: Context) {
    try {
        context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            .edit().putString(FUEL_ASKED_KEY, todayKst()).apply()
    } catch (e: Exception) {}
}

private fun todayKst(): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
        .apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
        .format(java.util.Date())

/** 주유 지출 한 건. 카테고리·세금 처리는 서버 기존 규칙을 그대로 탄다. */
private fun submitFuel(context: Context, amount: Int): Boolean {
    return try {
        val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val userId = prefs.getString("user_id", null) ?: return false
        val body = JSONObject().apply {
            put("user_id", userId); put("category", "연료비"); put("amount", amount)
            put("expense_type", "business"); put("expense_date", todayKst())
            put("memo", "퇴근 입력")
            // 같은 날 두 번 눌러도 한 건만 남게 한다.
            put("client_uuid", "fuel-$userId-${todayKst()}")
        }
        val c = authConn("$SERVER_URL/api/expenses", "POST").apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true
        }
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        c.disconnect()
        code in 200..299
    } catch (e: Exception) { false }
}

/* ★★ [2026-12-07] 간편 홈용 호출료·통행료 한 줄.
 *  입력 창이 **기본 홈의 근무 카드 안(출근 중)과 수동 퇴근 때만** 떴다. 간편 홈 기사와 자동퇴근 기사는
 *  한 번도 못 봐서 7일 동안 호출료 81건·통행료 69건이 0원으로 남았다(서버 실측).
 *  여기서 스스로 목록을 받아 한 줄을 띄우고, 누르면 같은 팝업을 연다. 비어 있으면 아무것도 안 그린다. */
@Composable
fun CallFeeReminder(accent: androidx.compose.ui.graphics.Color) {
    val context = LocalContextCompat()
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<CallFeeItem>>(emptyList()) }
    var common by remember { mutableStateOf<List<Int>>(emptyList()) }
    var tolls by remember { mutableStateOf<List<CallFeeItem>>(emptyList()) }
    var tollCommon by remember { mutableStateOf<List<Int>>(emptyList()) }
    var show by remember { mutableStateOf(false) }
    suspend fun reload() {
        try {
            val (a, b) = fetchCallFeePending(context); items = a; common = b
            val (c, d) = fetchTollPending(context); tolls = c; tollCommon = d
        } catch (e: Exception) {}
    }
    LaunchedEffect(Unit) { reload() }
    if (show) {
        CallFeeDialog(items = items, common = common, tollItems = tolls, tollCommon = tollCommon,
            askFuel = false, onDone = { show = false; scope.launch { reload() } })
    }
    if (items.isNotEmpty() || tolls.isNotEmpty()) {
        val lab = when {
            items.isEmpty() -> "🛣️ 통행료 ${tolls.size}건 비어 있어요 — 넣기"
            tolls.isEmpty() -> "🚕 호출료 ${items.size}건 비어 있어요 — 넣기"
            else -> "🚕 호출료 ${items.size}건 · 🛣️ 통행료 ${tolls.size}건 — 넣기"
        }
        TextButton(onClick = { show = true }, modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
            Text(lab, fontSize = 13.sp, color = accent, fontWeight = FontWeight.Bold)
        }
    }
}
