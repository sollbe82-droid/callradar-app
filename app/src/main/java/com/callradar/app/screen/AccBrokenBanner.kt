package com.callradar.app.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 자동기록이 풀렸을 때 홈 **맨 위**에 뜨는 한 줄. 눌러서 바로 켜러 간다.
 *
 * ★ 왜 맨 위로 올렸나 (2026-11-30 대표 보고)
 *   앱을 재설치·업데이트하면 안드로이드가 접근성 바인딩을 끊는다. 정상 동작이고
 *   스토어 자동 업데이트에서도 간혹 일어난다. 대표님은 원인을 알아 바로 켜지만,
 *   일반 기사에게는 **"어제까지 되던 자동기록이 오늘 안 된다"** 로만 보인다.
 *
 *   경고가 아예 없던 건 아니다 — '자동 기록' 행 안에 빨간 문구가 있었다.
 *   하지만 카드 중간이라 매출을 보러 들어온 기사의 눈에 안 들어온다.
 *   그 자리는 "켜러 들어간 사람"이 보는 자리고, 이 배너는 "안 켜진 줄 모르는 사람"이
 *   보는 자리다. 둘은 다른 문제라 둘 다 있어야 한다.
 *
 *   꺼졌을 때만 보인다 — 평소에는 아무 자리도 차지하지 않는다. 그래서 상설 경고가
 *   아니고, 기사가 무시하는 법을 배우게 되는 배너가 아니다.
 */
@Composable
fun AccBrokenBanner(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    /* 설정에 다녀오면 상태가 바뀐다. 화면이 다시 그려질 때마다 OS 를 다시 읽는다 —
     *  기억해 두면 "켰는데 경고가 안 사라진다"가 된다. 그게 더 나쁘다. */
    var tick by remember { mutableStateOf(0) }
    val broken = remember(tick) { com.callradar.app.AccessibilityState.isBroken(ctx) }
    if (!broken) return

    Row(
        modifier = modifier.fillMaxWidth()
            .background(Color(0xFF7F1D1D), RoundedCornerShape(12.dp))
            .clickable { tick++; com.callradar.app.AccessibilityOpen.go(ctx) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("⚠️ 자동 기록이 멈춰 있습니다", fontSize = 15.sp,
                fontWeight = FontWeight.Bold, color = Color(0xFFFEE2E2))
            Spacer(Modifier.height(3.dp))
            /* 왜 꺼졌는지를 말해준다. 이유를 모르면 기사는 앱이 고장났다고 생각한다. */
            Text("앱 업데이트로 접근성이 풀렸어요. 지금 운행은 기록되지 않습니다.",
                fontSize = 12.sp, color = Color(0xFFFCA5A5), lineHeight = 17.sp)
        }
        Spacer(Modifier.width(10.dp))
        Box(Modifier.background(Color(0xFFFCA5A5), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 7.dp)) {
            Text("켜기", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF7F1D1D))
        }
    }
}
