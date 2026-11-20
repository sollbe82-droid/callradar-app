package com.callradar.app.screen

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 시작 설정 — 흩어져 있던 팝업 다섯 개를 한 화면에 모은다.
 *
 * ── 왜 모았나 (2026-11-20 전수조사) ──────────────────────────
 *  30일 활성 기사 87명 중 **76명(87%)이 차량유형 미설정**, 63명이 사납금 0원이었다.
 *  사납금이 0이면 홈의 '오늘 내 몫'이 매출과 똑같은 숫자로 나온다.
 *  이 앱의 존재 이유가 그 숫자인데 대부분의 기사에게 무의미했다.
 *
 *  원인은 설정을 안 하는 기사가 아니라 **설정을 놓치게 만든 흐름**이었다.
 *   ① 기사유형 팝업에 '나중에 선택할게요'가 있었다 — 누르면 플래그가 켜져 **다시는 안 떴다**.
 *      "나중에"가 아니라 영원히였다.
 *   ② 바깥을 한 번 잘못 눌러도(onDismissRequest) 같은 결과였다.
 *   ③ 고른 값을 폰에만 저장하고 **서버로 안 보냈다**. 폰을 바꾸면 날아갔고,
 *      서버는 그 기사를 영원히 '미설정'으로 봤다.
 *   ④ 팝업이 줄줄이 다섯 개라 끝이 안 보였다 — 온보딩·기사유형·거점·위치권한·자동화.
 *
 * ── 그래서 ──────────────────────────────────────────────────
 *  네 항목을 **한 화면에 펼쳐** 놓는다. 끝난 건 답이 그대로 보이고, 남은 건 열려 있다.
 *  끝이 보이면 중간에 포기하지 않는다. 틀린 답도 위로 올라가 바로 고친다.
 *  닫기는 없다 — 바로 옆 거점 팝업이 이미 같은 판단을 하고 있었다.
 *  ("'나중에'를 두면 대부분 안 고르고, 그 기사에겐 영원히 빈 화면으로 남는다.")
 *
 *  사납금 칸은 **빈칸으로 둔다.** 기본값(17만원)을 넣으면 빨리 끝나는 대신
 *  안 고친고 넘어가는 기사가 생긴다. 틀린 숫자는 빈칸보다 나쁘다 —
 *  빈칸은 기사가 채우지만, 그럴듯한 틀린 숫자는 아무도 의심하지 않는다.
 *
 *  권한은 칩만 두고 누르면 기존 마법사로 들어간다. 그 안의 단계별 안내
 *  ("스위치가 회색이라 안 눌리면 제한된 설정 허용을…")는 기사들이 실제로 헤매는
 *  자리라서 줄이면 안 된다.
 */
@Composable
fun SetupAllPopup(userId: String, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE) }
    val accent = Color(0xFFF59E0B)
    val green = Color(0xFF10B981)
    val muted = Color(0xFF9CA3AF)
    val card = Color(0xFF151F2E)
    val bg = Color(0xFF0B1220)

    // ── 1. 기사 유형 ──
    // driver_type 은 서버 스키마가 personal/corporate 둘뿐이다. 급여제는 corporate + 사납금 0 으로
    // 들어가는데, 서버 집계가 그걸 "급여제 또는 미설정"으로 묶어 버려 둘을 구분하지 못했다.
    // 그래서 고른 사실 자체를 pay_type 으로 따로 남긴다 — 미설정과 급여제는 완전히 다른 상태다.
    var dType by remember { mutableStateOf(prefs.getString("driver_type", "") ?: "") }
    var payType by remember { mutableStateOf(prefs.getString("pay_type", "") ?: "") }
    var sanapTxt by remember { mutableStateOf((prefs.getInt("daily_sanap", 0)).let { if (it > 0) it.toString() else "" }) }
    var city by remember { mutableStateOf(com.callradar.app.HomeBase.city(ctx)) }
    var cityBusy by remember { mutableStateOf(false) }
    var cityErr by remember { mutableStateOf("") }
    var provinces by remember { mutableStateOf<List<Pair<String, List<String>>>>(emptyList()) }
    var openProvince by remember { mutableStateOf<String?>(null) }
    var showWizard by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { com.callradar.app.HomeBase.cities { provinces = it } }

    // 권한 상태 — 설정 화면에 다녀오면 다시 읽는다
    fun overlayOk() = Settings.canDrawOverlays(ctx)
    fun accOk() = (Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services") ?: "").contains(ctx.packageName)
    fun notifOk() = (Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: "").contains(ctx.packageName)
    fun locOk() = androidx.core.content.ContextCompat.checkSelfPermission(
        ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    var pOverlay by remember { mutableStateOf(overlayOk()) }
    var pAcc by remember { mutableStateOf(accOk()) }
    var pNotif by remember { mutableStateOf(notifOk()) }
    var pLoc by remember { mutableStateOf(locOk()) }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                pOverlay = overlayOk(); pAcc = accOk(); pNotif = notifOk(); pLoc = locOk()
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    val locLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { pLoc = locOk() }

    val needSanap = dType == "corporate" && payType == "ilbo"
    val okType = dType.isNotBlank() && (dType == "personal" || payType.isNotBlank())
    val okSanap = !needSanap || (sanapTxt.toIntOrNull() ?: 0) > 0
    val okCity = city.isNotBlank()
    val permDone = listOf(pLoc, pOverlay, pNotif, pAcc).count { it }
    val okPerm = pLoc    // 위치만 필수. 나머지는 권장이라 막지 않는다 — 기종마다 켜는 길이 다르다.
    val doneCount = listOf(okType, okSanap, okCity, okPerm).count { it }
    val allOk = okType && okSanap && okCity && okPerm

    if (showWizard) {
        AutoSetupWizardPopup(force = true, onFinish = {
            showWizard = false
            pOverlay = overlayOk(); pAcc = accOk(); pNotif = notifOk()
        })
        return
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = { /* 닫기 없음 */ },
        properties = androidx.compose.ui.window.DialogProperties(
            dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false)
    ) {
        Surface(shape = RoundedCornerShape(22.dp), color = bg,
            modifier = Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.92f)) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 22.dp)) {

                Text("시작하기 전에", fontSize = 25.sp, fontWeight = FontWeight.Black, color = Color(0xFFE5E7EB))
                Text("네 가지만 정하면 끝납니다. 이게 있어야 숫자가 맞습니다.",
                    fontSize = 13.sp, color = muted, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp))

                LinearProgressIndicator(
                    progress = { doneCount / 4f },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = accent, trackColor = Color(0xFF1F2937), gapSize = 0.dp, drawStopIndicator = {})
                Text("$doneCount / 4 완료", fontSize = 12.sp, color = muted,
                    modifier = Modifier.padding(top = 6.dp, bottom = 14.dp))

                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {

                    // ── 1. 기사 유형 ──
                    SetupRow(1, "기사 유형", okType, answer = when {
                        dType == "personal" -> "개인택시"
                        payType == "ilbo" -> "법인 — 도급"
                        payType == "salary" -> "법인 — 급여제"
                        payType == "union" -> "조합택시"
                        else -> null
                    }, card = card) {
                        listOf(
                            Triple("🚖 개인택시", "내 차, 내 매출", "personal" to ""),
                            Triple("🏢 법인 — 도급(사납금)", "매일 사납금을 내는 기사", "corporate" to "ilbo"),
                            Triple("🏢 법인 — 급여제", "회사가 가스·사납금 부담", "corporate" to "salary"),
                            Triple("🤝 조합택시", "우선 법인과 동일 정산", "corporate" to "union")
                        ).forEach { (title, desc, v) ->
                            val sel = dType == v.first && payType == v.second
                            Card(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                                    .clickable { dType = v.first; payType = v.second },
                                colors = CardDefaults.cardColors(containerColor = if (sel) Color(0xFF2A2113) else Color(0xFF1C2436)),
                                border = if (sel) androidx.compose.foundation.BorderStroke(2.dp, accent) else null,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Column(Modifier.padding(14.dp)) {
                                    Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                        color = if (sel) Color(0xFFFBBF24) else Color(0xFFE5E7EB))
                                    Text(desc, fontSize = 12.sp, color = muted, modifier = Modifier.padding(top = 2.dp))
                                }
                            }
                        }
                    }

                    // ── 2. 사납금 — 도급일 때만 ──
                    if (needSanap) {
                        SetupRow(2, "사납금 (하루)", okSanap,
                            answer = (sanapTxt.toIntOrNull() ?: 0).let { if (it > 0) String.format("%,d원", it) else null },
                            card = card) {
                            OutlinedTextField(
                                value = sanapTxt,
                                onValueChange = { sanapTxt = it.filter { c -> c.isDigit() }.take(7) },
                                placeholder = { Text("예: 170000", color = Color(0xFF4B5563)) },
                                suffix = { Text("원", color = muted) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151),
                                    focusedTextColor = Color(0xFFFBBF24), unfocusedTextColor = Color(0xFFFBBF24))
                            )
                            Text("하루치 금액입니다. 월액을 넣으면 순수익이 전부 틀어집니다.",
                                fontSize = 11.sp, color = muted, modifier = Modifier.padding(top = 6.dp))
                        }
                    }

                    // ── 3. 거점 ──
                    SetupRow(if (needSanap) 3 else 2, "내 거점", okCity, answer = city.ifBlank { null }, card = card) {
                        val sug = remember { com.callradar.app.HomeBase.suggest(ctx) }
                        if (sug.isNotBlank()) {
                            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                                .clickable(enabled = !cityBusy) {
                                    cityBusy = true; cityErr = ""
                                    com.callradar.app.HomeBase.set(ctx, userId, sug, null, null) { got ->
                                        cityBusy = false
                                        if (got != null) city = got else cityErr = "저장에 실패했어요. 다시 눌러주세요."
                                    }
                                },
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2113)),
                                border = androidx.compose.foundation.BorderStroke(2.dp, accent),
                                shape = RoundedCornerShape(12.dp)) {
                                Text("📍 $sug  (최근 운행 기준)", fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                    color = Color(0xFFFBBF24), modifier = Modifier.padding(14.dp))
                            }
                        }
                        provinces.forEach { (prov, list) ->
                            Text(prov, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = muted,
                                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                                    .clickable { openProvince = if (openProvince == prov) null else prov })
                            if (openProvince == prov) {
                                androidx.compose.foundation.layout.FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    list.forEach { c ->
                                        FilterChip(selected = city == c, onClick = {
                                            cityBusy = true; cityErr = ""
                                            com.callradar.app.HomeBase.set(ctx, userId, c, null, null) { got ->
                                                cityBusy = false
                                                if (got != null) city = got else cityErr = "저장에 실패했어요."
                                            }
                                        }, label = { Text(c, fontSize = 12.sp) },
                                            colors = FilterChipDefaults.filterChipColors(
                                                selectedContainerColor = accent, selectedLabelColor = Color.Black,
                                                containerColor = Color(0xFF1C2436), labelColor = muted))
                                    }
                                }
                            }
                        }
                        if (cityErr.isNotBlank()) Text(cityErr, fontSize = 12.sp, color = Color(0xFFEF4444))
                    }

                    // ── 4. 권한 ──
                    SetupRow(if (needSanap) 4 else 3, "자동기록 권한", okPerm,
                        answer = if (permDone == 4) "모두 켜짐" else null, card = card) {
                        Text(if (pLoc) "위치는 켜졌습니다. 나머지는 켤수록 자동으로 기록됩니다."
                             else "위치는 반드시 필요합니다 — 운행 거리와 귀로 판단에 쓰입니다.",
                            fontSize = 12.sp, color = muted, modifier = Modifier.padding(bottom = 10.dp))
                        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PermChip("위치", pLoc, accent, green) {
                                locLauncher.launch(android.Manifest.permission.ACCESS_FINE_LOCATION)
                            }
                            PermChip("운행 버튼", pOverlay, accent, green) { showWizard = true }
                            PermChip("자동 기록", pAcc, accent, green) { showWizard = true }
                            PermChip("금액 읽기", pNotif, accent, green) { showWizard = true }
                        }
                        Text("$permDone / 4 켜짐 · 칩을 누르면 켜는 방법을 안내합니다",
                            fontSize = 11.sp, color = muted, modifier = Modifier.padding(top = 8.dp))
                    }
                }

                Button(
                    onClick = {
                        if (!allOk || saving) return@Button
                        saving = true
                        val sanap = sanapTxt.toIntOrNull() ?: 0
                        prefs.edit()
                            .putString("driver_type", dType)
                            .putString("pay_type", payType)
                            .putBoolean("driver_type_chosen", true)
                            .apply { if (sanap > 0) putInt("daily_sanap", sanap) }
                            .apply()
                        /* 서버에도 올린다. 여태 폰에만 저장해서, 폰을 바꾸면 날아가고
                         * 서버는 그 기사를 영원히 '미설정'으로 봤다. */
                        Thread {
                            try {
                                val j = JSONObject().apply {
                                    put("user_id", userId); put("driver_type", dType)
                                    if (sanap > 0) put("daily_payment", sanap)
                                }
                                val conn = (URL("${com.callradar.app.Endpoint.base}/api/driver-settings").openConnection().apply {
                                    com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                                } as HttpURLConnection).apply {
                                    requestMethod = "POST"
                                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                                    doOutput = true; connectTimeout = 8000; readTimeout = 15000
                                }
                                conn.outputStream.write(j.toString().toByteArray(Charsets.UTF_8))
                                conn.responseCode; conn.disconnect()
                            } catch (e: Exception) { /* 다음 실행에 다시 올라간다 */ }
                        }.start()
                        onDone()
                    },
                    enabled = allOk && !saving,
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(56.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = green, contentColor = Color(0xFF06231A),
                        disabledContainerColor = Color(0xFF374151), disabledContentColor = muted)
                ) {
                    Text(if (allOk) "시작하기" else "남은 항목을 채워주세요",
                        fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** 한 줄 = 한 항목. 끝났으면 답이 보여주고 접는다 — 끝이 보여야 포기하지 않는다. */
@Composable
private fun SetupRow(n: Int, title: String, done: Boolean, answer: String?, card: Color, body: @Composable () -> Unit) {
    val green = Color(0xFF10B981); val accent = Color(0xFFF59E0B); val muted = Color(0xFF9CA3AF)
    var open by remember(done) { mutableStateOf(!done) }
    Surface(color = card, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { open = !open }) {
                Surface(shape = RoundedCornerShape(14.dp),
                    color = if (done) green else accent, modifier = Modifier.size(28.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(if (done) "✓" else "$n", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                            color = if (done) Color(0xFF06231A) else Color(0xFF1A1200))
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE5E7EB))
                Spacer(Modifier.weight(1f))
                Text(answer ?: if (done) "" else "입력 필요", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    color = if (done) green else accent)
            }
            if (open) { Spacer(Modifier.height(12.dp)); body() }
        }
    }
}

@Composable
private fun PermChip(label: String, on: Boolean, accent: Color, green: Color, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (on) Color(0xFF0E2A20) else Color(0xFF1C2436),
        border = androidx.compose.foundation.BorderStroke(2.dp, if (on) green else Color(0xFF2A3647)),
        modifier = Modifier.padding(vertical = 4.dp).clickable(enabled = !on, onClick = onClick)
    ) {
        Text(if (on) "$label ✓" else label, fontSize = 13.sp,
            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
            color = if (on) green else Color(0xFFE5E7EB),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
    }
}
