package com.callradar.app.screen

/* ─────────────────────────────────────────────────────────────
 *  회사 조건  [2026-11-24]
 *
 *  법인택시 조건은 전부 비공개다. 사납금도, 어떤 차를 주는지도, 근무형태도.
 *  알려면 그 회사까지 직접 가야 한다. 조합택시는 **출자금만 공개**고,
 *  매달 나가는 돈(기본회비·특별회비)은 공식 홈페이지에서도 그림으로만 있다.
 *
 *  [공개 원칙 — 대표 지시]
 *   "누구나 자유롭게, 법적인 툴 안에서, 제재 없이."
 *    · 1명이 적어도 바로 공개한다. 게이트를 걸면 아무것도 안 열린다
 *      (실측: 등록된 회사 6곳이 전부 1명씩이었다).
 *    · 대신 **인원수를 같이 적는다.** 1명이면 참고, 8명이면 사실 — 판단은 보는 사람이.
 *    · 값이 갈리면 범위로 보여준다. 조건이 사람마다 다른 게 실체다.
 *    · 적은 사람이 누구인지는 어디에도 안 띄운다.
 *
 *  [돈 숫자는 명세서에서 온다]
 *   급여명세서 모듈이 이미 회사명·실수령·공제내역을 저장하고 역산 검증까지 한다.
 *   그래서 여기서 손으로 받는 건 **명세서에 안 나오는 것만** —
 *   출자금, 차량, 근무형태, 그리고 탈퇴 시 출자금을 돌려받았는지.
 *   마지막 것이 조합택시에서 가장 비싼 정보이고, **나간 사람만 안다.**
 * ───────────────────────────────────────────────────────────── */

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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

private val SRV: String get() = com.callradar.app.Endpoint.base

private fun conn(url: String, method: String): HttpURLConnection =
    (URL(url).openConnection().apply {
        com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
        connectTimeout = 8000; readTimeout = 20000
    } as HttpURLConnection).apply { requestMethod = method }

/** 회사 카드 한 장. 비어 있는 칸은 비워둔다 — 모르는 걸 지어내지 않는다. */
data class CompanyCard(
    val name: String,
    val orgType: String,      // corporate | coop | ""
    val drivers: Int,
    val payslips: Int,
    val sanapMin: Int, val sanapMax: Int,
    val joinMin: Int, val joinMax: Int,
    val baseMin: Int, val baseMax: Int,
    val extraMin: Int, val extraMax: Int,
    val payMin: Int, val payMax: Int,
    val workTypes: List<String>,
    val cars: List<String>,
    val refundFull: Int, val refundPartial: Int, val refundNone: Int
)

private fun won(v: Int) = String.format("%,d", v)

/** 범위 표기. 같으면 한 값, 다르면 범위. 억지로 하나로 수렴시키지 않는다. */
private fun range(min: Int, max: Int, suffix: String = "원"): String = when {
    min <= 0 && max <= 0 -> ""
    min == max || max <= 0 -> "${won(min)}$suffix"
    min <= 0 -> "${won(max)}$suffix"
    else -> "${won(min)}~${won(max)}$suffix"
}

private fun strList(o: JSONObject, key: String): List<String> {
    val a = o.optJSONArray(key) ?: return emptyList()
    return (0 until a.length()).mapNotNull { a.optString(it, null) }.filter { it.isNotBlank() }
}

suspend fun fetchCompanies(): List<CompanyCard> = withContext(Dispatchers.IO) {
    try {
        val txt = conn("$SRV/api/companies?limit=300", "GET").inputStream.bufferedReader().readText()
        val arr = JSONObject(txt).optJSONArray("companies") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("company", "").ifBlank { o.optString("company_key", "") }
            if (name.isBlank()) return@mapNotNull null
            CompanyCard(
                name = name,
                orgType = o.optString("org_type", ""),
                drivers = o.optInt("drivers", 0),
                payslips = o.optInt("payslips", 0),
                sanapMin = o.optInt("sanap_min", 0), sanapMax = o.optInt("sanap_max", 0),
                joinMin = o.optInt("join_min", 0), joinMax = o.optInt("join_max", 0),
                baseMin = o.optInt("base_min", 0), baseMax = o.optInt("base_max", 0),
                extraMin = o.optInt("extra_min", 0), extraMax = o.optInt("extra_max", 0),
                payMin = o.optInt("pay_min", 0), payMax = o.optInt("pay_max", 0),
                workTypes = strList(o, "work_types"), cars = strList(o, "cars"),
                refundFull = o.optInt("refund_full", 0),
                refundPartial = o.optInt("refund_partial", 0),
                refundNone = o.optInt("refund_none", 0)
            )
        }
    } catch (e: Exception) { emptyList() }
}

/** 회사 고르기용 씨앗 목록 — 서울 법인 154곳 + 협동조합 49곳(조합 공개자료). */
suspend fun fetchCompanyNames(q: String): List<Pair<String, String>> = withContext(Dispatchers.IO) {
    try {
        val enc = java.net.URLEncoder.encode(q, "UTF-8")
        val txt = conn("$SRV/api/companies/list?q=$enc", "GET").inputStream.bufferedReader().readText()
        val arr = JSONObject(txt).optJSONArray("items") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val n = o.optString("name", ""); if (n.isBlank()) null
            else n to (o.optString("gu", "").ifBlank { if (o.optString("type") == "coop") "협동조합" else "" })
        }
    } catch (e: Exception) { emptyList() }
}

@Composable
fun CompanyScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cards by remember { mutableStateOf<List<CompanyCard>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var showMine by remember { mutableStateOf(false) }
    /* ★★ [2026-11-24] 개인택시 탭.
     *  실측(서버): 최근 30일 활동 기사 88명 중 **개인택시가 45명**이고 법인은 32명이다.
     *  회사 조건은 법인 전용이라 활동 기사 절반이 열어도 볼 게 없었다.
     *  개인택시 기사에게 같은 자리를 차지하는 비공개 정보는 **면허 시세**다 —
     *  찾아보니 공식 공개 데이터가 없고 중개업체가 부르는 값뿐이었다. 구조가 같으니 화면도 같이 쓴다.
     *  org_type='personal' 로만 가르고, 회사명 자리에는 지역이 들어간다(예: '서울 개인택시'). */
    var tab by remember { mutableStateOf(0) }   // 0 = 법인·조합, 1 = 개인택시

    suspend fun reload() { cards = fetchCompanies(); loading = false }
    LaunchedEffect(Unit) { reload() }

    val shown = remember(cards, query, tab) {
        cards.filter { (if (tab == 1) it.orgType == "personal" else it.orgType != "personal") &&
                       (query.isBlank() || it.name.contains(query)) }
    }

    Column(Modifier.fillMaxSize().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, contentPadding = PaddingValues(0.dp)) { Text("←", fontSize = 20.sp, color = AppTheme.text) }
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f)) {
                Text("회사 조건", color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text("기사들이 적은 것 · 회사 공식 정보 아님", color = AppTheme.muted, fontSize = 11.sp)
            }
            Button(onClick = { showMine = true }, colors = ButtonDefaults.buttonColors(containerColor = AppTheme.accent),
                shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                Text("내 회사 적기", color = androidx.compose.ui.graphics.Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row {
            listOf("법인 · 조합", "개인택시 면허").forEachIndexed { i, label ->
                FilterChip(selected = tab == i, onClick = { tab = i },
                    label = { Text(label, fontSize = 12.sp) }, modifier = Modifier.padding(end = 6.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
            placeholder = { Text(if (tab == 1) "지역 검색" else "회사 이름 검색", color = AppTheme.muted, fontSize = 13.sp) },
            modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(10.dp))

        when {
            loading -> Text("불러오는 중…", color = AppTheme.muted, fontSize = 13.sp)
            shown.isEmpty() -> Column {
                Text(if (tab == 1) "아직 적힌 면허 거래가 없습니다." else "아직 적힌 회사가 없습니다.",
                    color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                /* 빈 화면을 '없다'로 끝내지 않는다. 비어 있는 게 곧 할 일이다. */
                Text(if (tab == 1)
                        "면허 시세는 어디에도 공개돼 있지 않습니다 — 중개업체가 부르는 값뿐입니다.\n산 가격을 적어두면 뒤에 사는 사람이 봅니다."
                     else
                        "내 회사를 먼저 적으면 그 회사가 열립니다.\n급여명세서를 올리면 사납금·실수령은 자동으로 들어갑니다.",
                    color = AppTheme.muted, fontSize = 12.sp)
            }
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shown) { c -> CompanyCardView(c) }
            }
        }
    }

    if (showMine) MyCompanyDialog(onDone = {
        showMine = false
        scope.launch { loading = true; reload() }
    })
}

@Composable
private fun CompanyCardView(c: CompanyCard) {
    val isCoop = c.orgType == "coop"
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                // 인원수가 신뢰도 표시다. 1명이면 참고, 8명이면 사실 — 판단은 보는 사람이 한다.
                Text("현재 ${c.drivers}명" + if (c.payslips > 0) " · 명세서 ${c.payslips}장" else "",
                    color = AppTheme.muted, fontSize = 11.sp)
            }
            if (isCoop) Text("협동조합", color = AppTheme.green, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            if (c.orgType == "personal") Text("개인택시 면허", color = AppTheme.green, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))

            if (c.orgType == "personal") {
                // 면허가는 join_fee 칸을 그대로 쓴다. 테이블을 새로 만들 이유가 없다.
                if (c.joinMin > 0 || c.joinMax > 0) Line("면허 거래가", range(c.joinMin, c.joinMax), strong = true)
                if (c.payMin > 0 || c.payMax > 0) Line("월 수입(명세서)", range(c.payMin, c.payMax))
            } else if (isCoop) {
                /* 조합택시 — 출자금만 공개고 나머지는 비공개다.
                 *  기사가 묻는 건 "매달 얼마 나가나"이므로 그 합계를 맨 위에 둔다. */
                val monthly = (c.baseMin + c.extraMin).let { lo ->
                    val hi = c.baseMax + c.extraMax
                    if (lo <= 0 && hi <= 0) "" else range(lo, hi)
                }
                if (monthly.isNotBlank()) Line("월에 나가는 돈", monthly, strong = true)
                if (c.baseMin > 0 || c.baseMax > 0) Line("  기본회비", range(c.baseMin, c.baseMax))
                if (c.extraMin > 0 || c.extraMax > 0) Line("  특별회비", range(c.extraMin, c.extraMax))
                if (c.joinMin > 0 || c.joinMax > 0) Line("출자금", range(c.joinMin, c.joinMax))
                val rTot = c.refundFull + c.refundPartial + c.refundNone
                if (rTot > 0) Line("탈퇴 출자금", "전액 ${c.refundFull} · 일부 ${c.refundPartial} · 못 받음 ${c.refundNone}",
                    strong = c.refundNone > 0)
            } else {
                if (c.sanapMin > 0 || c.sanapMax > 0) Line("사납금(일)", range(c.sanapMin, c.sanapMax), strong = true)
            }
            if (c.workTypes.isNotEmpty()) Line("근무형태", c.workTypes.joinToString(" · "))
            if (c.cars.isNotEmpty()) Line("차량", c.cars.joinToString(" · "))
            if (c.payMin > 0 || c.payMax > 0) Line("실수령(명세서)", range(c.payMin, c.payMax))

            val anything = c.sanapMin > 0 || c.joinMin > 0 || c.baseMin > 0 || c.payMin > 0 ||
                c.workTypes.isNotEmpty() || c.cars.isNotEmpty()
            if (!anything) {
                Spacer(Modifier.height(2.dp))
                // 빈 칸이 "이거 아는 사람?"이 된다.
                Text("아직 조건이 안 적혔습니다", color = AppTheme.muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun Line(label: String, value: String, strong: Boolean = false) {
    if (value.isBlank()) return
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(label, color = AppTheme.muted, fontSize = 12.sp, modifier = Modifier.width(112.dp))
        Text(value, color = if (strong) AppTheme.accent else AppTheme.text,
            fontSize = if (strong) 14.sp else 13.sp,
            fontWeight = if (strong) FontWeight.Bold else FontWeight.Normal)
    }
}

/* ── 내 회사 적기 ───────────────────────────────────────────── */

@Composable
private fun MyCompanyDialog(onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var company by remember { mutableStateOf("") }
    var suggest by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var orgType by remember { mutableStateOf("corporate") }
    var workType by remember { mutableStateOf("") }
    var car by remember { mutableStateOf("") }
    var sanap by remember { mutableStateOf("") }
    var joinFee by remember { mutableStateOf("") }
    var baseFee by remember { mutableStateOf("") }
    var extraFee by remember { mutableStateOf("") }
    var isFormer by remember { mutableStateOf(false) }
    var refund by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }

    // 회사명을 목록에서 고르게 해 표기를 묶는다. 없으면 그대로 직접 적어도 된다.
    LaunchedEffect(company) {
        suggest = if (company.length >= 1) fetchCompanyNames(company).take(6) else emptyList()
    }

    AlertDialog(
        onDismissRequest = { if (!sending) onDone() },
        containerColor = AppTheme.card,
        title = { Text("내 회사 조건 적기", color = AppTheme.text, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("적은 사람이 누구인지는 어디에도 표시되지 않습니다.", color = AppTheme.muted, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = company, onValueChange = { company = it }, singleLine = true,
                    label = { Text("회사명", fontSize = 12.sp) }, modifier = Modifier.fillMaxWidth())
                // 목록에 없으면 직접 적게 둔다 — 실측으로 조합 목록에 없는 회사가 있었다.
                suggest.forEach { (n, gu) ->
                    Text("$n${if (gu.isNotBlank()) "  ($gu)" else ""}",
                        color = AppTheme.accent, fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().clickable { company = n }.padding(vertical = 4.dp))
                }
                Spacer(Modifier.height(8.dp))
                Row {
                    listOf("corporate" to "법인", "coop" to "협동조합", "personal" to "개인택시").forEach { (v, l) ->
                        FilterChip(selected = orgType == v, onClick = { orgType = v }, label = { Text(l, fontSize = 12.sp) },
                            modifier = Modifier.padding(end = 6.dp))
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text("근무형태", color = AppTheme.muted, fontSize = 11.sp)
                Row {
                    listOf("1일2교대", "격일제", "야간전용", "도급").forEach { w ->
                        FilterChip(selected = workType == w, onClick = { workType = w }, label = { Text(w, fontSize = 11.sp) },
                            modifier = Modifier.padding(end = 4.dp))
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = car, onValueChange = { car = it }, singleLine = true,
                    label = { Text("차량 (쏘나타/K5/아이오닉 등)", fontSize = 12.sp) }, modifier = Modifier.fillMaxWidth())

                if (orgType == "personal") {
                    Spacer(Modifier.height(6.dp))
                    NumField(joinFee, { joinFee = it }, "면허 거래가 (원)")
                    Text("회사명 칸에는 지역을 적어주세요 (예: 서울 개인택시).", color = AppTheme.muted, fontSize = 10.sp)
                } else if (orgType == "corporate") {
                    Spacer(Modifier.height(6.dp))
                    NumField(sanap, { sanap = it }, "일 사납금 (원)")
                    Text("명세서를 올리시면 실수령은 자동으로 들어갑니다.", color = AppTheme.muted, fontSize = 10.sp)
                } else {
                    Spacer(Modifier.height(6.dp))
                    NumField(joinFee, { joinFee = it }, "출자금 (원)")
                    NumField(baseFee, { baseFee = it }, "월 기본회비 (원)")
                    NumField(extraFee, { extraFee = it }, "월 특별회비 (원)")
                }

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = isFormer, onCheckedChange = { isFormer = it })
                    Text("지금은 나왔습니다 (전 소속)", color = AppTheme.text, fontSize = 12.sp)
                }
                if (isFormer && orgType == "coop") {
                    /* 나간 사람만 아는 정보다. 조합택시에서 가장 비싸다 —
                     *  2,500만원을 넣는 사람한테 이보다 중요한 게 없다. */
                    Text("출자금 돌려받으셨나요?", color = AppTheme.muted, fontSize = 11.sp)
                    Row {
                        listOf("full" to "전액", "partial" to "일부", "none" to "못 받음").forEach { (v, l) ->
                            FilterChip(selected = refund == v, onClick = { refund = v }, label = { Text(l, fontSize = 11.sp) },
                                modifier = Modifier.padding(end = 4.dp))
                        }
                    }
                }
                if (err.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(err, color = AppTheme.red, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !sending && company.isNotBlank(), onClick = {
                sending = true; err = ""
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        submitCompanyInfo(context, company, orgType, workType, car, sanap, joinFee, baseFee, extraFee, isFormer, refund)
                    }
                    sending = false
                    if (r == null) onDone() else err = r
                }
            }) { Text(if (sending) "저장 중…" else "저장", color = AppTheme.accent, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(enabled = !sending, onClick = onDone) { Text("닫기", color = AppTheme.muted) } }
    )
}

@Composable
private fun NumField(v: String, onV: (String) -> Unit, label: String) {
    OutlinedTextField(value = v, onValueChange = { onV(it.filter { c -> c.isDigit() }.take(9)) },
        singleLine = true, label = { Text(label, fontSize = 12.sp) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth())
}

/** 저장. 성공이면 null, 실패면 보여줄 메시지. */
private fun submitCompanyInfo(
    context: Context, company: String, orgType: String, workType: String, car: String,
    sanap: String, joinFee: String, baseFee: String, extraFee: String,
    isFormer: Boolean, refund: String
): String? {
    return try {
        val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val userId = prefs.getString("user_id", null) ?: return "로그인 정보가 없습니다"
        val body = JSONObject().apply {
            put("user_id", userId); put("company", company.trim()); put("org_type", orgType)
            if (workType.isNotBlank()) put("work_type", workType)
            if (car.isNotBlank()) put("car_model", car.trim())
            sanap.toIntOrNull()?.let { if (it > 0) put("daily_payment", it) }
            joinFee.toIntOrNull()?.let { if (it > 0) put("join_fee", it) }
            baseFee.toIntOrNull()?.let { if (it > 0) put("monthly_base_fee", it) }
            extraFee.toIntOrNull()?.let { if (it > 0) put("monthly_extra_fee", it) }
            put("is_former", isFormer)
            if (refund.isNotBlank()) put("refund_result", refund)
        }
        val c = conn("$SRV/api/companies/info", "POST").apply {
            setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true
        }
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        if (code in 200..299) { c.disconnect(); null }
        else {
            val msg = try { JSONObject(c.errorStream.bufferedReader().readText()).optString("error", "") } catch (e: Exception) { "" }
            c.disconnect()
            if (msg.isNotBlank()) msg else "저장 실패 ($code)"
        }
    } catch (e: Exception) { "저장 실패: ${e.message}" }
}
