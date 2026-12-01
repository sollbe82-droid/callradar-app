package com.callradar.app.screen

/* ═══════════════════════════════════════════════════════════════════════
 *  첫 실행 — 딱 하나만 켜게 한다.                         [2026-11-29]
 *
 *  왜 새로 만들었나 (실측):
 *    가입 768명 중 **운행을 한 건이라도 기록한 사람이 273명(35.5%)** 뿐이다.
 *    495명이 깔고 한 번도 못 썼다. 그런데 한 번이라도 쓴 사람은 D7 유지율 44% 다.
 *    벽은 첫날 하나뿐이고, 그 벽 앞에 우리가 할 일을 여덟 개 쌓아뒀다:
 *      SetupAllPopup — "네 가지만 정하면 끝납니다"  0/4 완료 · 0/4 켜짐
 *    앱이 뭘 해주는지 보기도 전에 차량유형·사납금·거점·근무시간을 묻고,
 *    권한 네 개를 함께 내밀었다.
 *
 *  그 설정들이 정말 먼저 필요했나 — 아니다.
 *    688콜 뛴 기사도, 667콜 뛴 기사도 차량유형이 비어 있다(활성 87명 중 74명, 85%).
 *    즉 **없어도 앱은 돌아간다.** 먼저 물을 이유가 없었다.
 *
 *  그래서 첫 화면은 하나만 요구한다 — 접근성. 이것만 켜지면 운행이 저절로 쌓이고,
 *  나머지는 **쓸 이유가 생긴 순간**에 묻는다:
 *    차량유형·사납금 → 첫 운행이 기록된 뒤, 홈 머리의 한 줄이 묻는다(이미 있다)
 *    화면 위 표시   → 플로팅을 켤 때
 *    위치           → GPS 기록을 쓸 때
 *    배터리         → 자동기록이 끊겼을 때
 *
 *  말도 바꿨다. '접근성'은 기사에게 무서운 단어다 — "택시앱 화면 읽기"로 부른다.
 *  삼성 '제한된 설정'은 **켜기를 시도했는데 안 켜졌을 때만** 보여준다.
 *  (여태 항상 떠 있어서, 대부분에게 필요 없는 경고가 화면을 채웠다.)
 *
 *  기존 SetupAllPopup 은 지우지 않는다 — 더보기에 남겨 한 번에 다 하고 싶은 사람이 쓴다.
 * ═══════════════════════════════════════════════════════════════════════ */

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun accOn(ctx: Context): Boolean =
    (Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services") ?: "")
        .contains("com.callradar.app/com.callradar.app.NaviIntentReceiver")

/* 설정 화면 모양을 흉내 낸 작은 미리보기 한 장. 실제 캡처가 아니라 그린 것이라
 *  기기·OS 버전이 달라도 안 틀어진다(캡처를 쓰면 기종마다 다른 화면이 거짓말이 된다). */
@Composable
private fun StepPreview(num: String, caption: String, body: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).background(Color(0xFF374151), CircleShape),
            contentAlignment = Alignment.Center) {
            Text(num, fontSize = 11.sp, color = Color(0xFFE5E7EB), fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(caption, fontSize = 11.sp, color = Color(0xFF9CA3AF))
            Spacer(Modifier.height(5.dp))
            Box(Modifier.fillMaxWidth().background(Color(0xFFF3F4F6), RoundedCornerShape(10.dp))) { body() }
        }
    }
}

@Composable
fun FirstRunSetup(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val tick = com.callradar.app.MainActivity.permCheckTick.value

    var on by remember(tick) { mutableStateOf(accOn(ctx)) }
    /* 켜러 갔다 왔는지. 돌아왔는데도 꺼져 있으면 그때만 삼성 안내를 띄운다. */
    var tried by remember { mutableStateOf(false) }
    var celebrated by remember { mutableStateOf(false) }

    LaunchedEffect(tick) {
        val now = accOn(ctx)
        if (now && !on) { on = true }
        if (now) celebrated = true
    }

    fun open(i: Intent) {
        try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
    }

    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color(0xFF0A0E1A), Color(0xFF111827), Color(0xFF0A0E1A)))
        )
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(28.dp))

            /* ── 아이콘: 켜지면 초록 체크로 바뀐다. 상태가 한눈에 보여야 한다. */
            val ring by animateColorAsState(
                if (celebrated) Color(0xFF10B981) else Color(0xFFF59E0B), label = "ring"
            )
            val pop by animateFloatAsState(
                if (celebrated) 1f else 0.96f,
                animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy), label = "pop"
            )
            Box(
                Modifier.size(104.dp).scale(pop)
                    .background(ring.copy(alpha = 0.14f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(if (celebrated) "✓" else "🤖", fontSize = if (celebrated) 48.sp else 44.sp, color = ring)
            }

            Spacer(Modifier.height(26.dp))

            Crossfade(targetState = celebrated, label = "head") { done ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!done) {
                        Text("운행을 저절로 적어드립니다",
                            fontSize = 25.sp, fontWeight = FontWeight.Black,
                            color = Color(0xFFE5E7EB), textAlign = TextAlign.Center, lineHeight = 33.sp)
                        Spacer(Modifier.height(12.dp))
                        Text("딱 하나만 켜면 됩니다.",
                            fontSize = 15.sp, color = Color(0xFF9CA3AF), textAlign = TextAlign.Center)
                    } else {
                        Text("켜졌습니다",
                            fontSize = 27.sp, fontWeight = FontWeight.Black,
                            color = Color(0xFF10B981), textAlign = TextAlign.Center)
                        Spacer(Modifier.height(12.dp))
                        Text("이제 콜을 잡으면 저절로 적힙니다.\n아무것도 안 하셔도 됩니다.",
                            fontSize = 15.sp, color = Color(0xFF9CA3AF),
                            textAlign = TextAlign.Center, lineHeight = 23.sp)
                    }
                }
            }

            Spacer(Modifier.height(32.dp))

            if (!celebrated) {
                /* ── 카드 하나. 무엇을·왜 — 두 줄이면 충분하다. */
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF151C2C)),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text("택시앱 화면 읽기", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE5E7EB))
                        Spacer(Modifier.height(8.dp))
                        Text("우버·카카오 화면에 뜬 요금과 목적지를 그대로 옮겨 적습니다. " +
                             "손으로 입력하실 일이 없어집니다.",
                            fontSize = 13.sp, color = Color(0xFF9CA3AF), lineHeight = 20.sp)
                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider(color = Color(0xFF1F2937))
                        Spacer(Modifier.height(14.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("🔒", fontSize = 13.sp)
                            Spacer(Modifier.width(8.dp))
                            Text("읽은 내용은 기사님 기록을 만드는 데만 씁니다. 밖으로 나가지 않습니다.",
                                fontSize = 11.sp, color = Color(0xFF6B7280), lineHeight = 17.sp)
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                /* ★★ [2026-11-29 대표 질문] "접근성 자동으로 켜기 이런 건 안 되나."
                 *  안 된다. 안드로이드가 막는다 — 접근성은 화면을 다 읽는 권한이라
                 *  WRITE_SECURE_SETTINGS(시스템 앱 전용)가 있어야 켤 수 있다.
                 *  악성 앱이 몰래 켜는 걸 막으려는 설계라 우회할 방법도 없고, 우회해서도 안 된다.
                 *
                 *  그래서 줄일 수 있는 건 **헤매는 시간**뿐이다.
                 *  여태 설정 화면으로 보내놓고 끝이었다 — 거기서 뭘 눌러야 하는지는 안 알려줬다.
                 *  두 번이면 끝나는 일인데 그 두 번을 모르면 그냥 나간다.
                 *  실제 화면 모양을 그대로 그려서 미리 보여준다. */
                Text("켜러 가면 이 화면이 열립니다", fontSize = 12.sp, color = Color(0xFF6B7280))
                Spacer(Modifier.height(10.dp))
                Column(Modifier.fillMaxWidth()) {
                    StepPreview(
                        num = "1", caption = "이 스위치를 켜고",
                        body = {
                            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("콜레이더 자동기록", fontSize = 13.sp, color = Color(0xFF374151), fontWeight = FontWeight.Medium)
                                Spacer(Modifier.weight(1f))
                                Box(Modifier.width(38.dp).height(22.dp)
                                    .background(Color(0xFFD1D5DB), RoundedCornerShape(11.dp)),
                                    contentAlignment = Alignment.CenterStart) {
                                    Box(Modifier.padding(start = 3.dp).size(16.dp)
                                        .background(Color.White, CircleShape))
                                }
                            }
                        })
                    Spacer(Modifier.height(8.dp))
                    StepPreview(
                        num = "2", caption = "'허용'을 누르면 끝납니다",
                        body = {
                            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                Text("콜레이더를 사용하시겠어요?", fontSize = 13.sp,
                                    color = Color(0xFF374151), fontWeight = FontWeight.Medium)
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    Text("취소", fontSize = 13.sp, color = Color(0xFF9CA3AF))
                                    Spacer(Modifier.width(20.dp))
                                    Text("허용", fontSize = 13.sp, color = Color(0xFF2563EB), fontWeight = FontWeight.Bold)
                                }
                            }
                        })
                }

                Spacer(Modifier.height(22.dp))

                Button(
                    onClick = {
                        tried = true
                        /* 전체 목록이 아니라 **콜레이더 화면으로 바로** 간다(API 31+).
                         *  안 되는 기기에서만 전체 목록으로 떨어진다. */
                        /* [2026-11-30] 같은 딥링크가 네 파일에 흩어져 있었다 → AccessibilityOpen 하나로 모았다.
                         *  접근성은 기사가 제일 많이 막히는 지점이고, 입구가 파일마다 다르면
                         *  한 곳을 고쳐도 다른 곳은 옛 방식으로 남는다. */
                        com.callradar.app.AccessibilityOpen.go(ctx)
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B))
                ) {
                    Text("켜러 가기", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1F2937))
                }

                Spacer(Modifier.height(6.dp))
                TextButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) {
                    Text("나중에 할게요", fontSize = 14.sp, color = Color(0xFF6B7280))
                }

                /* ── 삼성 '제한된 설정' — **켜러 갔다 왔는데도 꺼져 있을 때만** 보여준다.
                 *  여태 항상 떠 있어서, 대부분에게 필요 없는 경고가 첫 화면을 채웠다. */
                AnimatedVisibility(visible = tried && !on, enter = fadeIn() + expandVertically()) {
                    Column {
                        Spacer(Modifier.height(18.dp))
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2A12)),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Text("아직 안 켜졌어요", fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold, color = Color(0xFFFDE68A))
                                Spacer(Modifier.height(6.dp))
                                Text("위 그림처럼 스위치를 켜고 '허용'까지 눌러야 합니다.\n\n" +
                                     "스위치가 아예 안 눌린다면 삼성 폰입니다 — 앱 정보 → 오른쪽 위 ⋮ → " +
                                     "'제한된 설정 허용'을 누른 뒤 다시 켜주세요.",
                                    fontSize = 12.sp, color = Color(0xFFFCD34D), lineHeight = 19.sp)
                                Spacer(Modifier.height(10.dp))
                                Button(
                                    onClick = {
                                        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:" + ctx.packageName)))
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF78350F))
                                ) { Text("앱 정보 열기", fontSize = 13.sp, color = Color(0xFFFDE68A)) }
                            }
                        }
                    }
                }
            } else {
                Button(
                    onClick = onDone,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981))
                ) {
                    Text("시작하기", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color(0xFF06281E))
                }
                Spacer(Modifier.height(16.dp))
                Text("사납금·차량 종류는 첫 운행이 기록된 뒤에 여쭤볼게요.",
                    fontSize = 12.sp, color = Color(0xFF6B7280), textAlign = TextAlign.Center)
            }

            Spacer(Modifier.height(40.dp))
        }
    }
}
