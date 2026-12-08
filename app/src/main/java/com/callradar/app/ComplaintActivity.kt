package com.callradar.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.callradar.app.ui.theme.CallRadarTheme
import com.callradar.app.screen.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 현장 민원(120) — 운행 중 본 문제를 120 문자로 바로 보낸다. (2026-12-08, 기사 건의 1단계)
 *
 *  ▸ 유형을 고르면 **지금 위치(주소)·시각**이 채워진 문장이 나온다. 기사는 한 줄 고치고 보내기만 누른다.
 *  ▸ 앱이 문자를 대신 보내지 않는다 — 구글 정책상 문자 앱이 아니면 발송 권한을 못 쓴다.
 *    문자 화면(받는 사람 120, 내용 채움)까지 열고 전송은 기사가 누른다. 본인 폰에서 나가므로 번호 인증도 필요 없다.
 *  ▸ 같은 문장을 여럿이 그대로 보내면 반복·중복 민원으로 묶여 종결될 수 있다 → '틀'만 주고 상황을 한 줄 쓰게 둔다.
 *  ▸ 보낸 기록(유형·주소·시각)만 이 폰에 남긴다. 서버로 보내지 않는다.
 */
class ComplaintActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CallRadarTheme { ComplaintScreen { finish() } } }
    }

    companion object {
        fun start(ctx: Context) {
            try { ctx.startActivity(Intent(ctx, ComplaintActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
        }
    }
}

private data class CType(val icon: String, val name: String, val body: String, val safety: Boolean = false)

private val TYPES = listOf(
    CType("🚕", "택시승강장 불법 주정차", "택시승강장에 일반 차량이 주정차해 있어 택시가 손님을 태우지 못하고 있습니다. 단속 부탁드립니다."),
    CType("🕳️", "도로 파손·포트홀", "도로가 파여 있어 차량 통행이 위험합니다. 보수 부탁드립니다."),
    CType("🚦", "신호등 고장·신호 문제", "신호등이 고장 났거나 신호 주기가 맞지 않아 위험합니다. 점검 부탁드립니다."),
    CType("🛣️", "차선·표지 훼손", "차선이나 도로표지가 지워져 잘 보이지 않습니다. 정비 부탁드립니다."),
    CType("🏚️", "승강장 시설 고장", "택시승강장 시설(표지판·조명·안내판 등)이 고장 나 있습니다. 수리 부탁드립니다."),
    CType("🚧", "공사·적치물로 통행 방해", "공사 자재나 적치물이 도로를 막고 있어 통행이 어렵습니다. 확인 부탁드립니다."),
    CType("✈️", "공항 불법 호객·불법 영업", "차량번호: (적어 주세요)\n위치: 인천공항 (T1/T2 · ○층 ○번 출구)\n내용: 택시 승차장 밖에서 승객에게 접근해 요금을 흥정하며 호객했습니다. (미터기 미사용 / 자가용·렌트 차량 영업이면 적어 주세요)\n영상 첨부합니다.", safety = true),
    CType("✏️", "기타", "")
)
private const val SAFETY_URL = "https://www.safetyreport.go.kr"

private const val HIST = "complaint_history"

private fun saveHistory(ctx: Context, type: String, addr: String) {
    try {
        val p = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val arr = try { JSONArray(p.getString(HIST, "[]")) } catch (e: Exception) { JSONArray() }
        val out = JSONArray().put(JSONObject().apply { put("t", System.currentTimeMillis()); put("type", type); put("addr", addr) })
        for (i in 0 until minOf(arr.length(), 29)) out.put(arr.get(i))
        p.edit().putString(HIST, out.toString()).apply()
    } catch (e: Exception) {}
}

private fun loadHistory(ctx: Context): List<Triple<Long, String, String>> = try {
    val arr = JSONArray(ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString(HIST, "[]"))
    (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Triple(o.optLong("t"), o.optString("type"), o.optString("addr")) } }
} catch (e: Exception) { emptyList() }

/** 지금 위치 → 사람이 읽는 주소. 위치를 모르면 빈 문자열(기사가 직접 쓴다). */
private fun currentAddress(ctx: Context): String {
    val lat = LocationTrackingService.currentLat; val lng = LocationTrackingService.currentLng
    if (lat == 0.0 && lng == 0.0) return ""
    return try {
        @Suppress("DEPRECATION")
        val a = android.location.Geocoder(ctx, Locale.KOREA).getFromLocation(lat, lng, 1)?.firstOrNull()
        (a?.getAddressLine(0) ?: "").replace("대한민국 ", "").trim()
    } catch (e: Exception) { "" }
}

@Composable
private fun ComplaintScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val accent = Color(0xFFF59E0B)
    var sel by remember { mutableStateOf<CType?>(null) }
    var addr by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var hist by remember { mutableStateOf(loadHistory(ctx)) }
    val now = remember { SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date()) }
    LaunchedEffect(Unit) { addr = withContext(Dispatchers.IO) { currentAddress(ctx) } }

    /* 서울 밖이면 120(서울시) 창구가 아니다 → 안전신문고로 보낸다. 공항 유형은 영상 첨부가 필요해 늘 안전신문고. */
    fun useSafety(t: CType) = t.safety || (addr.isNotBlank() && !addr.contains("서울"))
    fun compose(t: CType): String =
        if (t.safety) "[${t.name}]\n발생 시각: $now\n${t.body}"
        else "[${t.name}]\n위치: ${addr.ifBlank { "(위치를 적어 주세요)" }}\n시각: $now\n${t.body.ifBlank { "(내용을 적어 주세요)" }}"

    Column(Modifier.fillMaxSize().background(AppTheme.bg).verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 24.dp, bottom = 8.dp)) {
            TextButton(onClick = onBack) { Text("‹", fontSize = 22.sp, color = AppTheme.text) }
            Text("📢 현장 민원", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
        }
        Text("운행 중 본 문제를 신고합니다. 서울은 120 문자로, 공항·서울 밖이나 영상이 있는 신고는 안전신문고로 연결해요. 위치와 시각은 자동으로 채워져요.",
            fontSize = 12.sp, color = Color(0xFF9CA3AF), modifier = Modifier.padding(bottom = 12.dp))
        Text(if (addr.isBlank()) "📍 위치를 못 찾았어요 — 문장에서 직접 적어 주세요" else "📍 $addr",
            fontSize = 12.sp, color = accent, modifier = Modifier.padding(bottom = 10.dp))

        if (sel == null) {
            TYPES.forEach { t ->
                Card(Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable { sel = t; text = compose(t) },
                    colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(12.dp)) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(t.icon, fontSize = 18.sp); Spacer(Modifier.width(10.dp))
                        Text(t.name, fontSize = 14.sp, color = AppTheme.text, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text("›", color = Color(0xFF6B7280))
                    }
                }
            }
            if (hist.isNotEmpty()) {
                Text("보낸 기록", fontSize = 13.sp, color = AppTheme.text, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                val f = SimpleDateFormat("M/d HH:mm", Locale.KOREA)
                hist.take(10).forEach { (t, type, a) ->
                    Text("${f.format(Date(t))} · $type${if (a.isNotBlank()) " · $a" else ""}", fontSize = 11.sp, color = Color(0xFF9CA3AF), modifier = Modifier.padding(bottom = 3.dp))
                }
                Text("답변은 120에서 문자로 옵니다.", fontSize = 11.sp, color = Color(0xFF6B7280), modifier = Modifier.padding(top = 4.dp))
            }
        } else {
            val t = sel!!
            Text("${t.icon} ${t.name}", fontSize = 15.sp, color = AppTheme.text, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 6.dp))
            Text("상황을 한 줄이라도 직접 적어 주시면 처리될 가능성이 높아요. 같은 문장을 여럿이 보내면 한 건으로 묶여 종결될 수 있어요.",
                fontSize = 11.sp, color = Color(0xFF9CA3AF), modifier = Modifier.padding(bottom = 8.dp))
            OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp),
                textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, color = AppTheme.text))
            Spacer(Modifier.height(12.dp))
            if (useSafety(t)) {
                Text("안전신문고 신고 순서 (설치·로그인 없이 됩니다)\n① 아래 버튼 → 문장이 복사되고 안전신문고가 열려요\n② 안전신고 → '자동차·교통위반' 선택\n③ 영상 첨부 (한 개 130MB까지 · 넘으면 필요한 부분만 잘라서)\n④ 내용 칸에 붙여넣기 → 위치·차량번호·일시 확인\n⑤ 휴대폰 인증번호 입력 → 처리기관 확인 → 신청" +
                    (if (t.safety) "\n\n· 공항은 인천 관할이에요(처리기관: 인천 중구청 등). 자가용·렌트 불법 영업은 인천시 신고포상금 대상이에요.\n· 영상은 기관에만 제출하세요. 단톡방·SNS에 올리면 초상권 문제가 생길 수 있어요. 촬영은 안전한 거리에서." else ""),
                    fontSize = 12.sp, color = Color(0xFFD1D5DB), modifier = Modifier.padding(bottom = 10.dp))
                Button(onClick = {
                    try {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("신고 내용", text))
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SAFETY_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        saveHistory(ctx, t.name + " (안전신문고)", addr); hist = loadHistory(ctx); sel = null
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(ctx, "브라우저를 열 수 없어요", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }, modifier = Modifier.fillMaxWidth().height(50.dp), colors = ButtonDefaults.buttonColors(containerColor = accent), shape = RoundedCornerShape(12.dp)) {
                    Text("📋 복사하고 안전신문고 열기", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            } else Button(onClick = {
                try {
                    ctx.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:120")).apply {
                        putExtra("sms_body", text); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    saveHistory(ctx, t.name, addr); hist = loadHistory(ctx); sel = null
                } catch (e: Exception) {
                    android.widget.Toast.makeText(ctx, "문자 앱을 열 수 없어요", android.widget.Toast.LENGTH_SHORT).show()
                }
            }, modifier = Modifier.fillMaxWidth().height(50.dp), colors = ButtonDefaults.buttonColors(containerColor = accent), shape = RoundedCornerShape(12.dp)) {
                Text("✉️ 120 문자 화면 열기", color = Color.Black, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = { sel = null }, modifier = Modifier.fillMaxWidth()) { Text("다른 유형 고르기", color = Color(0xFF9CA3AF)) }
        }
    }
}
