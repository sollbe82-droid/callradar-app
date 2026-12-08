package com.callradar.app.screen

// [심플 모드 메뉴 · B안] 무탭 모드의 '메뉴'. B 스타일 아이콘 그리드 + 전체 메뉴(기존 더보기)로 폴백 + 홈 모드 전환.
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class MenuTile(val id: String, val icon: String, val label: String)

@Composable
fun SimpleMenuScreen(
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onFullMenu: () -> Unit,
    onSwitchClassic: () -> Unit
) {
    val context = LocalContext.current
    val exportScope = rememberCoroutineScope()   // [2026-08-28] 내보내기 티켓 발급용(네트워크)
    val accent = Color(0xFFF59E0B); val muted = Color(0xFF6B7280)
    // [v91] 캡처 버튼 표시 토글 — 간편모드에서도 바로 끌 수 있게.
    //  고급 설정 안에만 두면 '메뉴 → 고급설정 → 스크롤'로 두 단계라 거슬려서 끄려는 사람에겐 너무 멀다.
    var shotOn by remember {
        mutableStateOf(context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            .getBoolean("floating_shot", false))
    }

    // [3그룹 리빌딩] 기능명 나열 대신 기사의 하루 언어로: 오늘 일 / 더 벌기 / 내 살림
    val groups = listOf(
        "오늘 일" to listOf(
            MenuTile("records", "📋", "기록·정산"),
            MenuTile("expense", "🧾", "지출촬영"),
            MenuTile("track", "🗺️", "궤적")
        ),
        "더 벌기" to listOf(
            MenuTile("radar", "📡", "레이더"),
            MenuTile("airport", "✈️", "공항"),
            MenuTile("events", "🎪", "행사"),
            MenuTile("stats", "📊", "분석"),
            // [v95][유저제보] 인사이트는 핸들러만 있고 타일이 없어 홈 카드를 직접 켠 사람만 볼 수 있었다.
            //  "인사이트가 안 보인다"의 실제 원인. 메뉴에 노출한다.
            MenuTile("insights", "💡", "인사이트"),
            MenuTile("ranking", "🏆", "랭킹")
        ),
        "내 살림" to listOf(
            MenuTile("salary", "💰", "월급 예상"),
            MenuTile("tax", "🧾", "세무 리포트"),
            MenuTile("knowhow", "📝", "내 노하우"),
            MenuTile("namecard", "📇", "명함"),
            MenuTile("setup_help", "📖", "설치 도움말")
        )
    )

    fun handle(id: String) {
        when (id) {
            "namecard" -> try { com.callradar.app.NameCardActivity.start(context) } catch (e: Exception) {}
            "expense" -> try { com.callradar.app.ReceiptScanActivity.start(context, "지출") } catch (e: Exception) {}
            "knowhow" -> try { com.callradar.app.KnowhowActivity.start(context) } catch (e: Exception) {}
            "events" -> try { com.callradar.app.EventsActivity.start(context) } catch (e: Exception) {}
            "insights" -> try { com.callradar.app.InsightsActivity.start(context) } catch (e: Exception) {}
            "salary" -> try { com.callradar.app.CompanyProfileActivity.start(context) } catch (e: Exception) {}
            "tax" -> try { com.callradar.app.TaxReportActivity.start(context) } catch (e: Exception) {}
            "setup_help" -> { com.callradar.app.MainActivity.wizardReopen.value = true; onBack() }   // 홈으로 돌아가면 마법사가 위에 뜸
            else -> onOpen(id)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(AppTheme.bg)) {
        // B 스타일 뒤로가기 헤더
        Row(modifier = Modifier.fillMaxWidth().background(AppTheme.card).padding(top = 34.dp, start = 10.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("‹", fontSize = 24.sp, color = accent, fontWeight = FontWeight.Bold); Spacer(Modifier.width(4.dp)); Text("홈", fontSize = 14.sp, color = accent) }
            Spacer(Modifier.width(4.dp))
            Text("메뉴", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
        }

        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
            // [3그룹] 섹션 제목 + 3열 그리드
            groups.forEach { (title, tiles) ->
                Text(title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = accent, modifier = Modifier.padding(start = 2.dp, bottom = 6.dp, top = 4.dp))
                tiles.chunked(3).forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { t ->
                            Card(modifier = Modifier.weight(1f).height(84.dp).clickable { handle(t.id) }, colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(t.icon, fontSize = 22.sp); Spacer(Modifier.height(6.dp))
                                    Text(t.label, fontSize = 11.5.sp, color = AppTheme.text, fontWeight = FontWeight.Medium, maxLines = 1)
                                }
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }

            // [간편모드 피드백] "전체 메뉴로 3번 클릭" 제거 — 더보기의 주요 항목을 여기 직접 펼침(설정 · 도구)
            Text("설정 · 도구", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = accent, modifier = Modifier.padding(start = 2.dp, bottom = 6.dp, top = 4.dp))
            @Composable fun MenuRow(icon: String, label: String, desc: String, onClick: () -> Unit) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable { onClick() }, colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(icon, fontSize = 17.sp); Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(label, fontSize = 13.5.sp, color = AppTheme.text, fontWeight = FontWeight.Bold)
                            Text(desc, fontSize = 10.5.sp, color = muted, maxLines = 1)
                        }
                        Text("›", fontSize = 16.sp, color = muted)
                    }
                }
            }
            MenuRow("📢", "현장 민원", "승강장 불법주차·도로 파손·공항 불법 호객 — 위치 자동 신고") { com.callradar.app.ComplaintActivity.start(context) }
            if (com.callradar.app.BuildConfig.OWNER_AUTO_ACCEPT && com.callradar.app.UberReserveAlarm.isOwner(context)) {
                val ap = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                var aaOn by remember { mutableStateOf(ap.getBoolean("owner_auto_accept", false)) }
                MenuRow("🤖", "공항 예약 자동 수락 · ${if (aaOn) "켜짐" else "꺼짐"}", "쉴 때만 켜세요 · 인천공항·영종행만 · 하루 3건") {
                    aaOn = !aaOn; ap.edit().putBoolean("owner_auto_accept", aaOn).apply()
                    android.widget.Toast.makeText(context, if (aaOn) "자동 수락 켬 — 화면 잠금이 풀려 있어야 동작해요" else "자동 수락 끔", android.widget.Toast.LENGTH_LONG).show()
                }
            }
            if (com.callradar.app.UberReserveAlarm.isOwner(context)) MenuRow("🔔", "예약 알람 시연", "장거리 예약 요청이 오면 이렇게 울려요 · 3초 뒤 우버가 열려요") { com.callradar.app.UberReserveAlarm.demo(context) }
            MenuRow("⚙️", "기사 설정", "유형·사납금·가스·수수료·연차") { onOpen("driver_settings") }   // [#버그수정] settlement(일일마감)과 충돌하던 것 분리
            // [영업일 시각] 간편모드에서도 바로 설정 — 자정 넘긴 운행을 어느 날 매출로 묶을지 기준
            run {
                val prefs2 = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                var dsh by remember { mutableStateOf(prefs2.getInt("day_start_hour", 0)) }
                var showDsh by remember { mutableStateOf(false) }
                MenuRow("📅", "영업일 시작시각", if (dsh == 0) "자정 기준 · 야간·일차 기사님은 새벽으로" else "${dsh}시 기준 — 자정 넘긴 운행을 한 날로") { showDsh = true }
                if (showDsh) DayStartDialog(onDismiss = { showDsh = false }, onSaved = { dsh = it })   // [영업일 단일화] 공용 다이얼로그
            }
            /* [2026-11-15] 귀로 알림 — 거점 밖에서 운행이 끝나면 카카오·우버 화면 위에 잠깐 뜬다.
             *  화면에 뭐가 뜨는 걸 부담스러워하는 기사가 꽤 있다(캡처 버튼 선례). 끌 수 있게 둔다. */
            run {
                val p3 = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                var hsec by remember { mutableStateOf(p3.getInt(com.callradar.app.HomewardAlert.KEY_SEC, com.callradar.app.HomewardAlert.DEFAULT_SEC)) }
                var showHw by remember { mutableStateOf(false) }
                MenuRow("🏠", "복귀 콜 알림", if (hsec <= 0) "꺼짐 — 시외에서 운행 끝나도 안 떠요" else "${hsec}초 — 시외에서 운행 끝나면 복귀 콜 안내") { showHw = true }
                if (showHw) {
                    AlertDialog(onDismissRequest = { showHw = false },
                        title = { Text("복귀 콜 알림", color = AppTheme.text, fontWeight = FontWeight.Bold) },
                        text = { Column {
                            Text("거점 밖에서 운행이 끝나면 화면 위에 카드가 잠깐 떠요. 거점으로 돌아가는 콜이 잘 잡히는 동네를 1·2·3순위로 보여줍니다.", fontSize = 12.sp, color = muted)
                            Spacer(Modifier.height(4.dp))
                            Text("· 손가락은 그냥 통과해요 — 택시앱 버튼을 가리지 않습니다\n· 거점 안에서 끝난 운행엔 안 떠요\n· 추천할 동네가 하나도 없으면 안 떠요", fontSize = 11.sp, color = muted, lineHeight = 16.sp)
                            Spacer(Modifier.height(14.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(0 to "끔", 3 to "3초", 5 to "5초", 8 to "8초", 10 to "10초").forEach { (v, lb) ->
                                    FilterChip(selected = hsec == v, onClick = { hsec = v }, label = { Text(lb, fontSize = 11.sp, maxLines = 1, softWrap = false) },
                                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = androidx.compose.ui.graphics.Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
                                }
                            }
                        } },
                        confirmButton = { Button(onClick = {
                            com.callradar.app.HomewardAlert.setSec(context, hsec); showHw = false
                        }, colors = ButtonDefaults.buttonColors(containerColor = accent)) { Text("저장", color = androidx.compose.ui.graphics.Color.Black) } },
                        dismissButton = { OutlinedButton(onClick = { showHw = false }) { Text("취소") } },
                        containerColor = AppTheme.card)
                }
            }
            MenuRow("📄", "급여명세서 스캔", "촬영 한 번으로 전 항목 인식·실수령 역산") { try { com.callradar.app.PayslipScanActivity.start(context) } catch (e: Exception) {} }
            MenuRow("🧾", "매출 영수증 정산", "미터기 상세내역 촬영 → 빠진 금액 자동 채움") { try { com.callradar.app.ReceiptReconcileActivity.start(context) } catch (e: Exception) {} }
            MenuRow("📷", "과거기록 가져오기", "다른 앱 장부를 사진으로 불러오기") { try { com.callradar.app.ImageImportActivity.start(context) } catch (e: Exception) {} }
            run {
                val prefs = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                MenuRow(if (AppTheme.isDark) "☀️" else "🌙", if (AppTheme.isDark) "라이트 모드로" else "다크 모드로", "화면 테마 전환") {
                    val nd = !AppTheme.isDark
                    prefs.edit().putBoolean("dark_mode", nd).apply(); AppTheme.isDark = nd
                }
            }
            MenuRow("📸", if (shotOn) "캡처 버튼 끄기" else "캡처 버튼 켜기",
                if (shotOn) "운행 버튼 아래 · 콜 화면 찍어 공유" else "지금은 숨겨져 있어요") {
                shotOn = !shotOn
                val p = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                p.edit().putBoolean("floating_shot", shotOn).apply()
                // 플로팅이 떠 있으면 즉시 반영 (앱 껐다 켜야 보이면 켠 건지 만 건지 헷갈린다)
                val act = context as? com.callradar.app.MainActivity
                if (p.getBoolean("floating_on", false)) { act?.stopFloatingButton(); act?.startFloatingButton() }
            }
            // [2026-08-28] 브라우저로 그냥 열면 401 이라 티켓을 받아 연다(openExport). 홈모드와 같은 경로를 쓴다.
            MenuRow("📤", "내 운행기록 파일로 저장", "지금까지의 운행 전부 · 엑셀에서 열림") {
                val uid = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") ?: ""
                if (uid.isNotEmpty()) openExport(context, exportScope, "${Config.SERVER_URL}/api/export/$uid")
            }
            MenuRow("📤", "내 지출기록 파일로 저장", "주유·통행료 등 전부 · 엑셀에서 열림") {
                val uid = context.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") ?: ""
                if (uid.isNotEmpty()) openExport(context, exportScope, "${Config.SERVER_URL}/api/export/$uid/expenses")
            }

            // ══════════════════════════════════════════════════════════
            // [2026-08-28] 간편모드에서 안 보이던 것들을 **유형별로 묶어** 꺼낸다.
            //
            //  왜: 홈모드 더보기에만 있던 항목이 26개였고, 그중 계정·권리 관련은 "⋯ 계정·연결·고급 설정"
            //      카드 뒤에 통째로 숨어 있었다. 오늘 대표가 회원 탈퇴를 못 찾은 게 그 증상이다.
            //      개인정보처리방침 제6조는 "앱 내 더보기 > 회원 탈퇴"로 권리 행사가 가능하다고 고지한다.
            //
            //  어떻게: 26개를 그대로 나열하면 간편모드가 아니게 된다. 홈모드 더보기의 그룹 구조를 빌려
            //      **유형당 한 줄**로 묶고, 그 줄을 누르면 홈모드 더보기로 보낸다.
            //      버튼 모양·투명도 같은 홈모드 전용 설정과 이미 위에 있는 항목은 넣지 않는다.
            // ══════════════════════════════════════════════════════════
            Spacer(Modifier.height(14.dp))
            Text("계정 · 정보", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = accent,
                modifier = Modifier.padding(start = 2.dp, bottom = 6.dp))

            MenuRow("👤", "내 계정 · 다른 폰 연결", "이름 변경 · 계정 ID · 2·3폰 연결 · 계정 합치기") { onFullMenu() }
            MenuRow("🚕", "예약 · 공유", "단골 예약 요청 · 명함 공유 설정") { onFullMenu() }
            MenuRow("🌐", "정보 · 도움", "오픈톡방 · 내 운행 지도 · 계정 정보") { onFullMenu() }
            MenuRow("📄", "약관 · 개인정보", "서비스·위치기반·자동기록 약관 전문") {
                try { com.callradar.app.TermsListActivity.start(context) } catch (e: Exception) {}
            }
            MenuRow("🚪", "로그아웃 · 회원 탈퇴", "계정에서 나가거나 모든 기록을 삭제") { onFullMenu() }

            Spacer(Modifier.height(10.dp))
            // 홈 모드 되돌리기 — [위치수정] 맨 밑(weight)에서 전체 메뉴 바로 아래로 올림(너무 밑에 있다는 피드백).
            Card(modifier = Modifier.fillMaxWidth().clickable { onSwitchClassic() }, colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(14.dp)) {
                Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("🔄 기본 홈으로 전환", fontSize = 14.sp, color = AppTheme.text, fontWeight = FontWeight.Bold)
                        Text("심플 모드(베타)를 끄고 원래 화면으로", fontSize = 11.sp, color = muted)
                    }
                    Text("›", fontSize = 18.sp, color = muted)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
