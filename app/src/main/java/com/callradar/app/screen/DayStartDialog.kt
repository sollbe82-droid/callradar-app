package com.callradar.app.screen

// [영업일 단일화] 영업일 시작시각 설정 다이얼로그 — 기본홈·간편메뉴·더보기가 전부 이 하나를 씀.
//  (설정 UI가 3곳에서 제각각이라 유저 혼란 + 순환탭 오조작 사고(#103)가 났던 것의 근본 정리)
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DayStartDialog(onDismiss: () -> Unit, onSaved: (Int) -> Unit = {}) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
    val accent = Color(0xFFF59E0B); val muted = Color(0xFF6B7280)
    var h by remember { mutableStateOf(prefs.getInt("day_start_hour", 0)) }
    // [2026-11-14] 자정 걸친 운행 귀속 — 'end'(완료 시각, 미터기 기준) / 'start'(시작 시각)
    var rule by remember { mutableStateOf(prefs.getString("midnight_rule", "end") ?: "end") }
    /* [2026-11-15 제보: 은평/법인] "출퇴근시간이 일정하지 않은데 24시간 중 아무때나 풀어주실 수 없나요?"
     *  확인해보니 막혀 있었다 — 올림이 %13, 내림이 `if (h > 12) h = 12`라 **0~12시만** 고를 수 있었다.
     *  오후 교대 기사(14시·16시·18시 출근)는 자기 영업일 기준을 아예 설정할 수 없었다.
     *  막을 이유가 없다. 24시간 전부 연다. */
    fun label(v: Int) = when {
        v == 0 -> "자정 (0시)"
        v < 12 -> "오전 ${v}시"
        v == 12 -> "낮 12시"
        else -> "오후 ${v - 12}시 (${v}시)"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("영업일 시작 시각", color = AppTheme.text, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("하루의 시작을 이 시각으로 잡아요. 자정 넘긴 운행을 어느 날 매출로 묶을지 기준입니다.", fontSize = 12.sp, color = muted)
                Spacer(Modifier.height(4.dp))
                Text("· 일차 기사님: 오전 9~10시 → '오전 교대 ~ 다음날 교대'가 하루\n· 야간 기사님: 새벽 5~6시 → 심야 운행이 한 '오늘'\n· 주간 기사님: 자정 그대로", fontSize = 12.sp, color = muted, lineHeight = 18.sp)
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { h = (h + 23) % 24 }, shape = androidx.compose.foundation.shape.CircleShape, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(44.dp)) { Text("−", fontSize = 18.sp, color = accent) }
                    Text(label(h), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                    OutlinedButton(onClick = { h = (h + 1) % 24 }, shape = androidx.compose.foundation.shape.CircleShape, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(44.dp)) { Text("+", fontSize = 18.sp, color = accent) }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "자정", 5 to "새벽5", 6 to "오전6", 11 to "오전11", 16 to "오후4", 18 to "오후6").forEach { (v, lb) ->
                        FilterChip(selected = h == v, onClick = { h = v }, label = { Text(lb, fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
                    }
                }

                /* [2026-11-14] 자정을 걸친 운행을 어느 날로 셀 것인가.
                 *  제보: "11시50분 탑승, 자정 넘은 경우 다음날로 금액 잡히게 해줄 수 있나요?
                 *        미터기가 익일로 금액이 잡혀 정산이 틀어지네요."
                 *  미터기는 자정에 끊고, 야간 기사는 한 번 근무를 하루로 묶어야 사납금이 맞는다.
                 *  둘 다 진짜 요구라 기사가 고른다. 기본은 완료 시각(미터기 기준).
                 *  위 '영업일 시작 시각'이 경계를 잡으므로, 여기선 어느 시각을 쓸지만 정하면 된다. */
                Spacer(Modifier.height(16.dp))
                Text("자정을 걸친 운행", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                Text("23:50에 태워 자정 넘겨 내려드렸다면, 어느 날 매출로 잡을까요?",
                    fontSize = 12.sp, color = muted, modifier = Modifier.padding(top = 2.dp))
                Spacer(Modifier.height(8.dp))
                listOf(
                    Triple("완료 시각 기준", "미터기·전표와 같아요 (권장)", "end"),
                    Triple("시작 시각 기준", "손님 태운 날로 잡아요", "start"),
                    /* [2026-11-15 제보: 은평/법인] "메인화면에 출근 퇴근 있잖아요.
                     *  그거처럼 자유롭게 출퇴근할수있으면 좋을것 같기도 해요."
                     *  고정 시각이 아니라 출근 버튼을 누른 시점부터가 하루인 기사들이 있다.
                     *  설정을 바꿔가며 날짜를 끊는 꼼수를 안 써도 되게 한다. */
                    Triple("자유 출퇴근", "출근 누른 때부터 퇴근까지가 하루", "shift")
                ).forEach { (title, desc, v) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { rule = v }.padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = rule == v, onClick = { rule = v })
                        Column(Modifier.padding(start = 2.dp)) {
                            Text(title, fontSize = 14.sp, color = AppTheme.text)
                            Text(desc, fontSize = 11.sp, color = muted)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                prefs.edit().putInt("day_start_hour", h).putBoolean("day_start_set", true)
                    .putString("midnight_rule", rule).apply()
                // [투폰 동기화] 계정에도 저장 → 서브폰(2·3폰)도 같은 영업일 기준 사용 (기존 더보기 동작 흡수)
                val uid = prefs.getString("user_id", "") ?: ""
                if (uid.isNotEmpty()) Thread {
                    try {
                        val conn = (java.net.URL("${com.callradar.app.Endpoint.base}/api/user-settings").openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 6000
                            com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                        }
                        conn.outputStream.use { it.write(org.json.JSONObject().apply { put("user_id", uid.toIntOrNull() ?: uid); put("day_start", h); put("midnight_rule", rule) }.toString().toByteArray()) }
                        conn.responseCode
                    } catch (e: Exception) {}
                }.start()
                onSaved(h); onDismiss()
            }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = Color.Black, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("취소") } },
        containerColor = AppTheme.card
    )
}
