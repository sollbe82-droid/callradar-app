package com.callradar.app.screen

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/* ═══════════════════════════════════════════════════════════════════════
 * LPG 정산 — 한 화면.
 *
 * [대표 지적 2026-11-17] "그 기능이 잘 사용이 안 되는 것 같아. 이거를 좀 어떻게
 *  획기적으로 어디에다가 넣을지를 다시 재설정을 생각해 봐야 될 것 같아."
 *
 * 왜 안 쓰였나 — 기능이 없어서가 아니라 **찾을 수 없어서**였다.
 *  LPG 돈 설정이 여섯 개가 네 화면에 흩어져 있었다.
 *    · 부가세 환급률  → 더보기 › 기사설정
 *    · 리터당 할인    → 지출 탭 월 정산 카드 안쪽
 *    · 정산 단가      → 더보기 › 기사설정
 *    · 일 가스비      → 회사 프로필
 *  기사가 LPG 금액을 보는 자리는 월별 탭인데, 거기엔 환급률 안내 한 줄뿐이었다.
 *  그래서 **금액을 보는 자리에서 바로 열리는 한 화면**으로 모은다.
 *
 * 왜 기사 유형으로 가르나
 *  대표: "이건 도급제 회사에만 되는 거야. 근데 전액 월급제인 경우, 회사에서 가스를
 *        부담하는 경우에는 쓸 일이 없어. 개인 택시는 또 별도지. 조합 택시도 별도고."
 *  모두에게 같은 칸을 보여주니 대부분에게 쓸모가 없었다. 쓸모없는 칸이 섞인 화면은
 *  통째로 안 읽힌다 — 그게 이 기능이 묻힌 진짜 이유다.
 *  유형은 이미 있는 설정(driver_type · daily_sanap)으로 **자동 판별**하고,
 *  틀렸으면 기사가 그 자리에서 바꾼다. 새로 묻지 않는다.
 *
 * 왜 환급을 두 방식으로 받나
 *  대표: "대부분 퍼센테이지로 하는 게 아니라 단가로, 고정 단가로 바뀌는 것 같아."
 *  기존 앱은 `금액 × %` 하나뿐이었다. 리터당 정액이면 계산식 자체가 다르다
 *  (`리터 × 원`). 회사·지역마다 다르고 제도도 바뀌는 중이라 **둘 다 둔다.**
 *  하나로 통일하려다 틀린 쪽을 고르면 기사의 숫자가 조용히 틀어진다.
 * ═══════════════════════════════════════════════════════════════════════ */

/** 가스를 누가 내고, 무엇을 돌려받는가. 이것만 정하면 화면이 정해진다. */
enum class LpgPayer(val key: String, val label: String, val desc: String) {
    TAKEUP("takeup", "법인 도급(사납금)", "가스는 내가 내고, 회사가 월 합산으로 깎아준다"),
    SALARY("salary", "법인 월급제", "가스를 회사가 낸다 — 정산할 게 없다"),
    PERSONAL("personal", "개인택시", "가스는 전액 내 돈. 유가보조금은 내가 직접 받는다"),
    UNION("union", "조합택시", "조합을 통해 정산한다");

    companion object {
        fun from(key: String?) = values().firstOrNull { it.key == key }
        /** 이미 받아 둔 설정으로 짐작한다 — 기사에게 같은 걸 두 번 묻지 않는다. */
        fun guess(prefs: android.content.SharedPreferences): LpgPayer {
            val corporate = (prefs.getString("driver_type", "personal") ?: "personal") == "corporate"
            if (!corporate) return PERSONAL
            return if (prefs.getInt("daily_sanap", 0) > 0) TAKEUP else SALARY
        }
    }
}

/** 이번 달 LPG 가 결국 얼마였나. 화면도 이걸 쓰고, 월별 탭 요약도 이걸 쓴다. */
data class LpgResult(
    val payer: LpgPayer,
    val liters: Double,
    val receipt: Int,        // 영수증 합계 (실제로 긁은 돈)
    val discount: Int,       // 회사 리터당 할인
    val refund: Int,         // 유가보조금 / 부가세 환급
    val net: Int             // 실부담
)

object LpgSettle {
    fun prefs(ctx: Context) = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)

    fun payerOf(ctx: Context): LpgPayer {
        val p = prefs(ctx)
        val saved = p.getString("lpg_payer", "") ?: ""
        return LpgPayer.from(saved) ?: LpgPayer.guess(p)
    }

    fun compute(ctx: Context, liters: Double, receipt: Int): LpgResult {
        val p = prefs(ctx)
        val payer = payerOf(ctx)
        // 월급제는 회사가 낸다 — 영수증이 있더라도 내 부담은 0 이다.
        if (payer == LpgPayer.SALARY) return LpgResult(payer, liters, receipt, 0, 0, 0)

        // 회사 할인은 법인(도급·조합)에만 있다. 개인택시에 깎아줄 회사가 없다.
        val disc = if (payer == LpgPayer.TAKEUP || payer == LpgPayer.UNION)
            (liters * p.getInt("lpg_disc_per_l", 0)).toInt() else 0

        val refund = if ((p.getString("lpg_refund_mode", "percent") ?: "percent") == "perliter")
            (liters * p.getInt("lpg_refund_per_l", 0)).toInt()
        else receipt * p.getInt("lpg_refund_rate", 0) / 100

        return LpgResult(payer, liters, receipt, disc, refund, (receipt - disc - refund).coerceAtLeast(0))
    }
}

@Composable
fun LpgSettlementDialog(liters: Double, receipt: Int, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { LpgSettle.prefs(ctx) }
    val accent = Color(0xFFF59E0B); val muted = Color(0xFF9CA3AF)
    val green = Color(0xFF10B981); val red = Color(0xFFEF4444)

    var payer by remember { mutableStateOf(LpgSettle.payerOf(ctx)) }
    var discPerL by remember { mutableStateOf(prefs.getInt("lpg_disc_per_l", 0).let { if (it > 0) it.toString() else "" }) }
    var refundMode by remember { mutableStateOf(prefs.getString("lpg_refund_mode", "percent") ?: "percent") }
    var refundRate by remember { mutableStateOf(prefs.getInt("lpg_refund_rate", 0).let { if (it > 0) it.toString() else "" }) }
    var refundPerL by remember { mutableStateOf(prefs.getInt("lpg_refund_per_l", 0).let { if (it > 0) it.toString() else "" }) }

    // 미리보기는 저장 전 값으로 계산한다 — 넣으면서 바로 결과가 보여야 한다.
    val d = discPerL.toIntOrNull() ?: 0
    val discount = if (payer == LpgPayer.TAKEUP || payer == LpgPayer.UNION) (liters * d).toInt() else 0
    val refund = if (refundMode == "perliter") (liters * (refundPerL.toIntOrNull() ?: 0)).toInt()
                 else receipt * (refundRate.toIntOrNull() ?: 0) / 100
    val net = if (payer == LpgPayer.SALARY) 0 else (receipt - discount - refund).coerceAtLeast(0)

    fun save() {
        prefs.edit()
            .putString("lpg_payer", payer.key)
            .putInt("lpg_disc_per_l", (discPerL.toIntOrNull() ?: 0).coerceIn(0, 9999))
            .putString("lpg_refund_mode", refundMode)
            .putInt("lpg_refund_rate", (refundRate.toIntOrNull() ?: 0).coerceIn(0, 100))
            .putInt("lpg_refund_per_l", (refundPerL.toIntOrNull() ?: 0).coerceIn(0, 9999))
            .apply()
        onDismiss()
    }

    @Composable fun Line(label: String, value: String, color: Color, bold: Boolean = false) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = if (bold) 13.sp else 12.sp, color = if (bold) AppTheme.text else muted,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
            Text(value, fontSize = if (bold) 15.sp else 13.sp, fontWeight = FontWeight.Bold, color = color)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AppTheme.card,
        title = { Text("LPG 정산", color = AppTheme.text, fontWeight = FontWeight.Bold, fontSize = 18.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {

                // ① 이번 달 실적 — 먼저 숫자를 보여주고 그 밑에서 고치게 한다.
                //    뭘 넣는 건지 모르는 빈 칸부터 들이밀지 않는다.
                Card(colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(10.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Line("이번 달 주입량", String.format("%.1f L", liters), Color(0xFF60A5FA))
                        Line("영수증 합계", "-${String.format("%,d", receipt)}원", red)
                    }
                }

                // ② 유형 — 이미 아는 설정으로 찍어 두고, 틀리면 바꾸게 한다.
                Text("가스를 누가 내나", fontSize = 13.sp, color = muted)
                LpgPayer.values().forEach { pOpt ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = payer == pOpt, onClick = { payer = pOpt },
                            colors = RadioButtonDefaults.colors(selectedColor = accent, unselectedColor = muted))
                        Column(Modifier.padding(start = 2.dp)) {
                            Text(pOpt.label, fontSize = 13.sp, color = AppTheme.text, fontWeight = FontWeight.Bold)
                            Text(pOpt.desc, fontSize = 10.5.sp, color = muted)
                        }
                    }
                }

                if (payer == LpgPayer.SALARY) {
                    // 월급제는 넣을 게 없다. 빈 칸을 보여주느니 왜 없는지 말해준다.
                    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(10.dp)) {
                        Text("가스를 회사가 내므로 정산할 게 없어요.\n지출로 적어 두셔도 '내 부담'에는 들어가지 않습니다.",
                            fontSize = 12.sp, color = muted, modifier = Modifier.padding(12.dp))
                    }
                } else {
                    // ③ 회사 할인 — 법인에만 있다
                    if (payer == LpgPayer.TAKEUP || payer == LpgPayer.UNION) {
                        Text("리터당 할인 (회사 월 정산)", fontSize = 13.sp, color = muted)
                        OutlinedTextField(
                            value = discPerL, onValueChange = { discPerL = it.filter { c -> c.isDigit() }.take(4) },
                            label = { Text("원/L", color = muted) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text)
                        )
                        if (d > 500) Text("리터당 할인이 500원을 넘습니다. 월 총액을 적으신 건 아닌가요?",
                            color = red, fontSize = 11.sp)
                    }

                    // ④ 보조금·환급 — 퍼센트냐 리터당이냐를 **기사가 고른다**
                    Text(if (payer == LpgPayer.PERSONAL) "유가보조금" else "환급 / 보조금", fontSize = 13.sp, color = muted)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = refundMode == "perliter", onClick = { refundMode = "perliter" },
                            label = { Text("리터당 (원/L)", fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
                        FilterChip(selected = refundMode == "percent", onClick = { refundMode = "percent" },
                            label = { Text("금액의 %", fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
                    }
                    if (refundMode == "perliter") {
                        OutlinedTextField(
                            value = refundPerL, onValueChange = { refundPerL = it.filter { c -> c.isDigit() }.take(4) },
                            label = { Text("원/L", color = muted) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text)
                        )
                    } else {
                        OutlinedTextField(
                            value = refundRate, onValueChange = { refundRate = it.filter { c -> c.isDigit() }.take(3) },
                            label = { Text("%", color = muted) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text)
                        )
                    }

                    // ⑤ 결과 — 넣는 즉시 밑에서 다시 계산된다
                    HorizontalDivider(color = Color(0xFF374151))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Line("영수증 합계", "-${String.format("%,d", receipt)}원", red)
                        if (discount > 0) Line("할인 (${d} × ${String.format("%.1f", liters)}L)", "+${String.format("%,d", discount)}원", green)
                        if (refund > 0) Line(
                            if (refundMode == "perliter") "보조금 (${refundPerL.ifBlank { "0" }} × ${String.format("%.1f", liters)}L)"
                            else "환급 (${refundRate.ifBlank { "0" }}%)",
                            "+${String.format("%,d", refund)}원", green)
                        Line("실부담", "-${String.format("%,d", net)}원", red, bold = true)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { save() }, colors = ButtonDefaults.buttonColors(containerColor = accent)) {
                Text("저장", color = Color.Black, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss, border = BorderStroke(1.dp, Color(0xFF374151))) { Text("취소", color = muted) } }
    )
}
