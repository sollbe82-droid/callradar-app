package com.callradar.app

import android.content.Context
import android.content.Intent

/* ★ [2026-12-09 대표] 대표 개인 APK 전용 기능 모음. "스토어에 올리는 건 이런 흔적조차도 없게."
 *  이 폴더(src/owner)는 -PownerBuild=true 일 때만 빌드에 들어간다. 스토어 빌드는 src/ownerstub 의 빈 Owner 를 쓴다.
 *  우버 예약 알람·공항/초장거리 자동 수락·운행리스트 반응시간 기록·관련 메뉴·권한(WAKE_LOCK)·우버 패키지 조회 선언이 전부 여기 있다. */
data class OwnerMenu(val icon: String, val title: String, val sub: String, val action: (Context) -> Unit)

object Owner {
    const val ON = true
    private const val UBER = "com.ubercab.driver"

    fun noteFg(pkg: String) { UberReserveAlarm.fgPkg = pkg; UberReserveAlarm.fgAt = System.currentTimeMillis() }
    fun onUberNotif(ctx: Context, title: String, text: String, pi: android.app.PendingIntent?): Boolean = UberReserveAlarm.onUberNotif(ctx, title, text, pi)
    fun onUberScreen(svc: NaviIntentReceiver, allText: String) {
        try { trOnScreen(svc, allText) } catch (e: Exception) {}
        try { navToReservations(svc, allText) } catch (e: Exception) {}
        try { tryOwnerAutoAccept(svc, allText) } catch (e: Exception) {}
        try { checkAirportCard(svc, allText) } catch (e: Exception) {}
    }
    fun onUberClick(svc: NaviIntentReceiver, clickedText: String) {
        // [2026-12-10] 내가(자동 이동이) 누른 게 아닌 클릭 = 기사가 직접 만지는 중 → 이번 알람의 자동 이동은 거기서 끝낸다.
        if (navActive() && System.currentTimeMillis() - navAt > 1_500L) { navDone = true; svc.sendDebugLog("AUTO_NAV", "기사 조작 감지 — 자동 이동 중단") }
        if (clickedText.trim().startsWith("콜 수락")) try { trOnTap(svc) } catch (e: Exception) {}
    }
    fun testAction(ctx: Context, intent: Intent?): Boolean {
        when (intent?.action) {
            "com.callradar.app.OWNER_AUTO_ACCEPT" -> {
                if (UberReserveAlarm.isOwner(ctx)) ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit().putBoolean("owner_auto_accept", intent.getBooleanExtra("on", true)).apply()
                return true
            }
            "com.callradar.app.TEST_UBER_OFFER" -> { UberReserveAlarm.test(ctx.applicationContext); return true }
            // 필터 자동 맞춤 시험용: 알람이 방금 온 것처럼 3분 창만 연다(울리지도, 우버를 열지도 않는다)
            "com.callradar.app.OWNER_NAV_TEST" -> { UberReserveAlarm.lastAlarmAt = System.currentTimeMillis(); UberReserveAlarm.navArmAt = UberReserveAlarm.lastAlarmAt; navStep = 0; return true }
        }
        return false
    }
    fun menuItems(ctx: Context): List<OwnerMenu> {
        if (!UberReserveAlarm.isOwner(ctx)) return emptyList()
        val on = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getBoolean("owner_auto_accept", false)
        return listOf(
            OwnerMenu("🤖", "공항·초장거리 예약 자동 수락 · ${if (on) "켜짐" else "꺼짐"}", "인천공항·영종 하루 3건 · 140km+ 하루 1건 · 잠금 풀려 있어야 해요") { c ->
                val p = c.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val n = !p.getBoolean("owner_auto_accept", false); p.edit().putBoolean("owner_auto_accept", n).apply()
                android.widget.Toast.makeText(c, if (n) "🤖 자동 수락 켜짐" else "자동 수락 꺼짐", android.widget.Toast.LENGTH_LONG).show()
            },
            OwnerMenu("🔔", "예약 알람 시연", "공항 예약 요청이 오면 이렇게 울려요 · 3초 뒤 우버가 열려요") { c -> UberReserveAlarm.demo(c) }
        )
    }

    /* ★ [2026-12-08 대표 지시] 우버 공항 예약 자동 수락 — **대표 개인 폰 APK 전용** (true).
     *  실시간 콜은 물리 터치기가 맡고, 예약만 앱이 수락한다.
     *  스토어 빌드에선 상수 false 라 R8 이 본문을 지운다 → 구글 '읽기만' 신고와 무관.
     *  ▸ 조건: user 1 · 메뉴 토글(owner_auto_accept) ON · 우버 예약 목록 · 카드 도착지 인천공항/영종 · 김포 제외
     *  ▸ 하루 3건, 15초 간격. AUTO_ACCEPT 로그. 누른 뒤 8초 동안 다음 화면을 AUTO_ACCEPT_AFTER 로 남긴다.
     *  ▸ 확인창이 뜨면 한 번 더 누른다. */
    @Volatile var autoAcceptAt = 0L
    @Volatile var autoAcceptWatchUntil = 0L
    @Volatile var autoAcceptLastAfter = ""
    val INCHEON_ORIGIN = Regex("인천|영종|운서동|송도|청라|부평|계양|연수구|남동구|미추홀|검단|인스파이어")
    val AUTO_AIRPORT = Regex("인천국제공항|인천공항|제1여객터미널|제2여객터미널|영종|운서동|인스파이어|Incheon", RegexOption.IGNORE_CASE)
    fun nodeText(n: android.view.accessibility.AccessibilityNodeInfo?, sb: StringBuilder, depth: Int = 0) {
        if (n == null || depth > 12) return
        n.text?.toString()?.let { if (it.isNotBlank()) sb.append(it).append(" | ") }
        for (i in 0 until n.childCount) nodeText(n.getChild(i), sb, depth + 1)
    }
    fun clickUp(n: android.view.accessibility.AccessibilityNodeInfo?): Boolean {
        var c = n; var d = 0
        while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
        return c?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    fun tryOwnerAutoAccept(svc: NaviIntentReceiver, allText: String) {
        if (!true) return
        if (!UberReserveAlarm.isOwner(svc)) return
        val p = svc.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        if (!p.getBoolean("owner_auto_accept", false)) return
        val now = System.currentTimeMillis()
        if (now < autoAcceptWatchUntil) {
            val snap = allText.replace("\n", " / ").take(300)
            if (snap != autoAcceptLastAfter) { autoAcceptLastAfter = snap; svc.sendDebugLog("AUTO_ACCEPT_AFTER", snap) }
            if (allText.contains("예약") && !allText.contains("→")) {
                for (lab in listOf("확인", "수락", "예약 수락", "추가", "예약 추가", "확정")) {
                    findLabel(svc, lab)?.let {
                        if (press(svc, it)) { svc.sendDebugLog("AUTO_ACCEPT_CONFIRM", lab); autoAcceptWatchUntil = 0L; return }
                    }
                }
            }
            return
        }
        if (now - autoAcceptAt < 15_000L) return
        if (!allText.contains("수락") && !allText.contains("추가") && !allText.contains("Accept")) return
        // "추가"는 흔한 단어 — 우버 기회(예약) 화면에서만 누른다
        if (!(allText.contains("기회") || allText.contains("예약"))) return
        val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.KOREA).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date(now))
        val sameDay = p.getString("auto_accept_day", "") == day
        val cnt = if (sameDay) p.getInt("auto_accept_cnt", 0) else 0
        val farCnt = if (sameDay) p.getInt("auto_accept_far_cnt", 0) else 0
        /* [2026-12-09 대표] 공항(하루 3건) + 초장거리(대전 이하·부산 등, 140km 이상, 하루 1건 — 왕복이라 두 건은 못 뛴다). */
        val air = if (cnt < 3) findAirportCards(svc).firstOrNull() else null
        val far = if (air == null && farCnt < 1) findFarCards(svc).firstOrNull() else null
        val c = air ?: far
        if (c == null) {
            if (allText.contains("예약")) logMiss(svc, allText, "카드${scanCards(svc).size}장·조건맞는카드없음")
            return
        }
        if (press(svc, c.first)) {
            autoAcceptAt = now; autoAcceptWatchUntil = now + 8_000L; autoAcceptLastAfter = ""
            p.edit().putString("auto_accept_day", day)
                .putInt("auto_accept_cnt", cnt + (if (air != null) 1 else 0))
                .putInt("auto_accept_far_cnt", farCnt + (if (far != null) 1 else 0)).apply()
            val flat = c.second.replace("\n", " ").replace(" | ", " · ").take(300)
            svc.sendDebugLog(if (air != null) "AUTO_ACCEPT" else "AUTO_ACCEPT_FAR", flat)
            UberReserveAlarm.accepted(svc, if (air != null) "✈️ 공항 예약 자동 수락" else "🛣️ 초장거리 예약 자동 수락", flat)
        }
    }

    val FAR_KM = 140.0
    /* ★ [2026-12-09 대표] "어제와 오늘 예약 화면이 달라졌어." 우버가 화면을 바꾸면 버튼 이름·출발/도착 배치가 바뀐다.
     *  그래서 (1) 수락 버튼 이름을 여러 개 받는다 (2) '→' 가 없어도 줄 순서로 출발·도착을 가른다
     *  (3) 카드 단위는 '수락 버튼이 딱 하나 들어 있는 가장 큰 묶음'으로 잡는다 (옆 카드 글자가 섞이지 않게)
     *  (4) 알람 직후인데 카드를 못 찾으면 화면 글자를 AUTO_ACCEPT_MISS 로 남긴다 — 다음엔 원인이 바로 보이게. */
    /* [2026-12-09 실측] 새 '기회' 탭 예약 카드의 버튼은 "추가"(content-desc). 카드에 km 는 없다. */
    private val ACCEPT_LABELS = listOf("추가", "수락", "예약 수락", "콜 수락", "수락하기", "요청 수락", "Accept", "Add")
    private fun isAcceptLabel(t: String?) = t != null && t.trim() in ACCEPT_LABELS
    private fun countAccept(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int = 0): Int {
        if (n == null || depth > 14) return 0
        var c = if (isAcceptLabel(n.text?.toString()) || isAcceptLabel(n.contentDescription?.toString())) 1 else 0
        for (i in 0 until n.childCount) c += countAccept(n.getChild(i), depth + 1)
        return c
    }
    /** [수락 버튼, 카드 글자, 출발 부분, 도착 부분] 목록. */
    private data class Card(val btn: android.view.accessibility.AccessibilityNodeInfo, val text: String, val origin: String, val dest: String)
    private fun scanCards(svc: NaviIntentReceiver): List<Card> {
        val out = mutableListOf<Card>()
        val seen = HashSet<String>()
        // [2026-12-09 실측] 새 화면의 '추가' 버튼은 content-desc 뿐이라 findAccessibilityNodeInfosByText 로 0장이 나왔다 → 트리를 직접 훑는다.
        val btns = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 30) return
            if (isAcceptLabel(n.text?.toString()) || isAcceptLabel(n.contentDescription?.toString())) btns += n
            for (k in 0 until n.childCount) walk(n.getChild(k), d + 1)
        }
        for (root in svc.collectRoots(UBER)) walk(root, 0)
        run {
            for (btn in btns) {
                var card: android.view.accessibility.AccessibilityNodeInfo? = btn.parent; var best = ""; var depth = 0
                while (card != null && depth < 7) {
                    if (countAccept(card) > 1) break
                    val sb = StringBuilder(); nodeText(card, sb); best = sb.toString()
                    card = card.parent; depth++
                }
                if (best.isBlank() || !seen.add(best)) continue
                val (o, d) = if (best.split("→").size == 2) best.substringBefore("→") to best.substringAfter("→") else {
                    // 화살표 없는 배치: 줄 순서. 공항/영종 글자가 처음 나오는 줄부터가 도착, 그 앞이 출발(시각·요금 줄 포함).
                    val segs = best.split(" | ").map { it.trim() }.filter { it.isNotEmpty() }
                    val di = segs.indexOfFirst { AUTO_AIRPORT.containsMatchIn(it) }
                    if (di >= 0) segs.take(di).filter { it != "인천광역시" && it != "인천" }.joinToString(" | ") to segs.drop(di).joinToString(" | ")
                    else best to ""
                }
                out += Card(btn, best, o, d)
            }
        }
        return out
    }
    /* ★ [2026-12-09 대표] 우버 새 UI: 예약은 '기회' 탭 → 유형(예약) → 결과 보기 를 거쳐야 보인다.
     *  유형 창의 예약/공항 선택지는 글자가 없는 버튼이라 직접 못 고른다. 다만 한 번 고른 필터는 유지된다("필터 적용됨").
     *  그래서 알람 직후 3분 동안만: 기회 탭이 아니면 기회 탭으로, 유형 창이 떠 있으면 '결과 보기'를 누른다.
     *  ▸ 대표가 우버 '기회 → 유형'에서 예약을 한 번 켜 두어야 한다(꺼져 있으면 AUTO_ACCEPT_MISS 에 남는다). */
    @Volatile private var navAt = 0L
    /* [2026-12-09 실측] 우버 Compose 버튼은 글자 없이 content-desc 만 있다 → findAccessibilityNodeInfosByText 가 못 찾을 때가 있다.
     *  트리를 직접 훑어 text/desc 가 정확히 같은 노드를 찾고, ACTION_CLICK 이 안 먹으면 그 자리를 제스처로 탭한다. */
    private fun findLabel(svc: NaviIntentReceiver, label: String): android.view.accessibility.AccessibilityNodeInfo? {
        var hit: android.view.accessibility.AccessibilityNodeInfo? = null
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 30 || hit != null) return
            if (n.contentDescription?.toString()?.trim() == label || n.text?.toString()?.trim() == label) { hit = n; return }
            for (k in 0 until n.childCount) walk(n.getChild(k), d + 1)
        }
        for (r in svc.collectRoots(UBER)) { walk(r, 0); if (hit != null) break }
        return hit
    }
    private fun clickDesc(svc: NaviIntentReceiver, label: String): Boolean {
        val n = findLabel(svc, label) ?: return false
        return press(svc, n)
    }

    /* [2026-12-09 실측] 유형 창: '필터 지우기'를 누르면 즉시 전부 해제되고 창은 남는다. 그 뒤 첫 번째 칸(예약)을 누르고
     *  '결과 보기' → 목록 상단에 '예약 / 승객 콜'. 선택지 3개는 글자 없는 CheckBox(예약·퀘스트·공항 순)라 위치 순서로 고른다.
     *  이 순서는 이전 필터 상태와 무관하게 항상 '예약만'으로 맞춘다. */
    @Volatile private var navStep = 0
    @Volatile private var navArmSeen = 0L
    @Volatile private var navCount = 0
    @Volatile private var navTabTries = 0
    @Volatile private var navDone = false
    private fun navActive() = System.currentTimeMillis() - UberReserveAlarm.navArmAt < 3 * 60_000L
    private fun uberCheckBoxes(svc: NaviIntentReceiver): List<android.view.accessibility.AccessibilityNodeInfo> {
        val out = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 25) return
            if (n.className?.toString()?.endsWith("CheckBox") == true) out += n
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        for (r in svc.collectRoots(UBER)) walk(r, 0)
        val r = android.graphics.Rect()
        return out.sortedWith(compareBy({ it.getBoundsInScreen(r); r.top / 40 }, { it.getBoundsInScreen(r); r.left }))
    }
    /* [2026-12-09 실측] 우버 새 화면은 ACTION_CLICK 이 true 를 돌려줘도 실제로는 안 눌린다(유형 창이 안 열림).
     *  → 그 버튼 자리를 손가락처럼 탭한다(개인 빌드만 제스처 권한이 있다). 실패하면 ACTION_CLICK 으로 물러선다. */
    fun press(svc: NaviIntentReceiver, n: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val r = android.graphics.Rect(); n.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            val path = android.graphics.Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            val ok = try { svc.dispatchGesture(android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null) } catch (e: Exception) { false }
            if (ok) return true
        }
        var c: android.view.accessibility.AccessibilityNodeInfo? = n; var d = 0
        while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
        return c?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    private fun tapNode(svc: NaviIntentReceiver, n: android.view.accessibility.AccessibilityNodeInfo): Boolean = press(svc, n)
    fun navToReservations(svc: NaviIntentReceiver, allText: String) {
        val p = svc.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        if (!p.getBoolean("owner_auto_accept", false) || !UberReserveAlarm.isOwner(svc)) return
        val now = System.currentTimeMillis()
        /* ★ [2026-12-10 대표] "우버를 열면 기회 탭이 계속 눌린다."
         *  원인 셋: ① 모든 예약 알림(단거리 포함)이 3분 창을 열었다 ② 하단 탭바엔 늘 '기회'가 보여서 이미 기회 탭에
         *  있어도(상세·다른 화면) 1.2초마다 다시 눌렀다 ③ 횟수 제한도, 기사가 만지면 멈추는 장치도 없었다.
         *  → 공항·장거리 후보 알림일 때만(navArmAt) · 알람당 누름 8번·기회 탭 2번까지 · 기사가 손대면 즉시 중단. */
        if (UberReserveAlarm.navArmAt != navArmSeen) { navArmSeen = UberReserveAlarm.navArmAt; navStep = 0; navCount = 0; navTabTries = 0; navDone = false }
        if (!navActive()) { navStep = 0; return }
        if (navDone) return
        if (now - navAt < 1_200L) return
        if (navCount >= 8) { navDone = true; svc.sendDebugLog("AUTO_NAV", "8번 눌러도 예약 목록에 못 감 — 중단"); return }
        val sheet = allText.contains("결과 보기") && allText.contains("필터 지우기")
        when {
            sheet -> {
                val boxes = uberCheckBoxes(svc)
                when (navStep) {
                    0, 1 -> if (clickDesc(svc, "필터 지우기")) { navStep = 2; navAt = now; navCount++; svc.sendDebugLog("AUTO_NAV", "유형 창 → 필터 지우기") }
                    2 -> if (boxes.size >= 3 && tapNode(svc, boxes[0])) { navStep = 3; navAt = now; navCount++; svc.sendDebugLog("AUTO_NAV", "유형 창 → 예약 선택 (칸 ${boxes.size}개)") }
                         else if (boxes.size < 3) { svc.sendDebugLog("AUTO_NAV", "유형 창 칸 ${boxes.size}개 — 배치가 바뀜, 중단"); navStep = 9 }
                    3 -> if (clickDesc(svc, "결과 보기")) { navStep = 4; navAt = now; navCount++; svc.sendDebugLog("AUTO_NAV", "유형 창 → 결과 보기") }
                }
            }
            // 필터 없는 목록에도 아래쪽에 '예약 · 승객 콜'이 있다(실측) → '필터 적용됨' 이 있고 퀘스트가 안 보여야 예약만 걸린 상태
            allText.contains("필터 적용됨") && allText.contains("승객 콜") && !allText.contains("퀘스트") -> { navStep = 0; navDone = true }
            allText.contains("유형") && allText.contains("둘러보기") && navStep < 9 -> if (clickDesc(svc, "유형")) { navStep = 1; navAt = now; navCount++; svc.sendDebugLog("AUTO_NAV", "기회 탭 → 유형 열기") }
            // 이미 기회 탭(둘러보기)이거나 카드 상세(예약 요청)면 누르지 않는다. 탭 이동은 알람당 두 번까지.
            allText.contains("기회") && allText.contains("메시지함") && !allText.contains("둘러보기") && !allText.contains("예약 요청") && navTabTries < 2 -> if (clickDesc(svc, "기회")) { navTabTries++; navAt = now; navCount++; svc.sendDebugLog("AUTO_NAV", "기회 탭으로") }
        }
    }

    @Volatile private var missLoggedAt = 0L
    private fun logMiss(svc: NaviIntentReceiver, allText: String, why: String) {
        val now = System.currentTimeMillis()
        if (now - missLoggedAt < 60_000L) return
        if (now > UberReserveAlarm.airportCheckUntil && now - UberReserveAlarm.lastAlarmAt > 5 * 60_000L) return   // 알람 직후에만
        missLoggedAt = now
        svc.sendDebugLog("AUTO_ACCEPT_MISS", "$why | ${allText.replace("\n", " / ").take(420)}")
    }

    /* 초장거리: 카드에 km 가 없다(새 화면) → ① 도착지 지역명 ② 카드 글자 속 km ③ 방금 온 예약 알림의 km(140+, 3분 안) 중 하나. */
    private val FAR_DEST = Regex("대전|세종|충청|충북|충남|천안|아산|청주|충주|경상|경북|경남|대구|부산|울산|창원|김해|포항|경주|구미|안동|진주|거제|통영|전라|전북|전남|광주광역시|전주|군산|익산|목포|여수|순천|강릉|속초|동해|삼척|제천|단양")
    fun findFarCards(svc: NaviIntentReceiver): List<Pair<android.view.accessibility.AccessibilityNodeInfo, String>> {
        val cs = scanCards(svc)
        val notifFar = UberReserveAlarm.lastNotifKm >= FAR_KM && System.currentTimeMillis() - UberReserveAlarm.lastAlarmAt < 3 * 60_000L
        return cs.filter { c ->
            val km = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*km", RegexOption.IGNORE_CASE).findAll(c.text).mapNotNull { it.groupValues[1].toDoubleOrNull() }.maxOrNull()
            (c.dest.isNotBlank() && FAR_DEST.containsMatchIn(c.dest)) || (km != null && km >= FAR_KM) || (notifFar && cs.size == 1)
        }.map { it.btn to it.text }
    }

    /** 도착지가 인천공항·영종(김포·고양 제외)이고 출발이 인천이 아닌 카드. */
    fun findAirportCards(svc: NaviIntentReceiver): List<Pair<android.view.accessibility.AccessibilityNodeInfo, String>> =
        scanCards(svc).filter { c ->
            // [2026-12-09] '중산동'은 영종에도 고양 일산에도 있다 — 동 이름만으로 판단하지 않는다.
            c.dest.isNotBlank() && !c.dest.contains("김포") && !c.dest.contains("고양") && !c.dest.contains("일산") &&
                AUTO_AIRPORT.containsMatchIn(c.dest) &&
                // [2026-12-09 대표] 서울·경기 출발만. 인천(운서동·송도 등)에서 공항 가는 콜은 "너무 싸서" 뺀다.
                !INCHEON_ORIGIN.containsMatchIn(c.origin)
        }.map { it.btn to it.text }

    /** 장거리 예약 알림 직후, 우버 화면에 인천공항 카드가 보이면 알람(자동 수락이 켜져 있으면 그쪽이 처리). */
    fun checkAirportCard(svc: NaviIntentReceiver, allText: String) {
        if (System.currentTimeMillis() > UberReserveAlarm.airportCheckUntil) return
        if (!UberReserveAlarm.isOwner(svc)) return
        if (!allText.contains("수락") && !allText.contains("추가")) return
        if (true && svc.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getBoolean("owner_auto_accept", false)) return
        val c = findAirportCards(svc).firstOrNull() ?: return
        svc.sendDebugLog("AIRPORT_CARD", c.second.replace("\n", " ").take(300))
        UberReserveAlarm.airportCardSeen(svc, c.second)
    }

    /* ★ [2026-12-09 대표] "녹화 안 해도 콜을 수락한 시간을 체크할 수 있나?"
     *  우버 운행리스트(Trip Radar) 콜카드: 뜬 시각 → '콜 수락' 탭 시각 → '매칭 진행 중' → 결과를 ms 로 남긴다.
     *  결과 문구는 우버 리소스로 확인: driver_offers_job_board_snackbar_invalidation = "모든 요청이 수락되었습니다".
     *  확정됐을 때의 화면 문구는 아직 모른다 → 매칭이 끝난 뒤 3초 동안 안 지면 다음 화면 글자를 TR_RESULT 로 남겨 배운다.
     *  ▸ 대표 폰(user 1)만. 카드엔 손님 출발·도착지가 있어 다른 기사 것은 모으지 않는다(위 호출료 절과 같은 원칙). */
    @Volatile var trCardAt = 0L
    @Volatile var trCardKey = ""
    @Volatile var trCardText = ""
    @Volatile var trTapAt = 0L
    @Volatile var trMatchAt = 0L
    @Volatile var trEndSeenAt = 0L
    @Volatile var trDone = true
    fun trFlat(t: String) = t.replace("\n", " / ").take(220)
    fun trTimes(now: Long) = "반응 ${trTapAt - trCardAt}ms · 매칭표시 ${if (trMatchAt > 0) "${trMatchAt - trTapAt}ms" else "-"} · 결과 ${now - trTapAt}ms"
    fun trOnScreen(svc: NaviIntentReceiver, t: String) {
        if (!UberReserveAlarm.isOwner(svc)) return
        val now = System.currentTimeMillis()
        if (t.contains("콜 수락") && t.contains("운행") && !t.contains("매칭 진행")) {
            val k = t.take(140)
            if (k != trCardKey) {
                trCardKey = k; trCardAt = now; trCardText = t; trTapAt = 0L; trMatchAt = 0L; trEndSeenAt = 0L; trDone = false
                svc.sendDebugLog("TR_CARD", "${trFlat(t)} | gps ${"%.5f".format(LocationTrackingService.currentLat)},${"%.5f".format(LocationTrackingService.currentLng)}")
            }
        }
        // 탭 이벤트를 못 받았어도 '매칭 진행 중'이 보이면 그 순간을 탭으로 본다(반응시간은 몇백 ms 늦게 잡힌다 — 표시해 둔다).
        if (!trDone && trTapAt == 0L && trCardAt > 0L && t.contains("매칭 진행")) {
            trTapAt = now; trMatchAt = now; svc.sendDebugLog("TR_TAP", "반응≤${now - trCardAt}ms (탭 이벤트 없음, 매칭화면 기준)")
        }
        if (trDone || trTapAt == 0L) return
        if (trMatchAt == 0L && t.contains("매칭")) trMatchAt = now
        if (t.contains("모든 요청이 수락되었습니다")) {
            trDone = true; svc.sendDebugLog("TR_LOST", "${trTimes(now)} | ${trFlat(trCardText).take(160)}"); return
        }
        if (now - trTapAt > 60_000L) { trDone = true; return }
        if (!t.contains("매칭") && !t.contains("콜 수락")) {
            if (trEndSeenAt == 0L) trEndSeenAt = now
            else if (now - trEndSeenAt > 3_000L) {
                trDone = true; svc.sendDebugLog("TR_RESULT", "${trTimes(now)} | 다음화면 ${trFlat(t).take(180)} | 카드 ${trFlat(trCardText).take(120)}")
            }
        }
    }
    fun trOnTap(svc: NaviIntentReceiver) {
        if (!UberReserveAlarm.isOwner(svc)) return
        val now = System.currentTimeMillis()
        if (trCardAt == 0L || now - trCardAt > 60_000L || trTapAt > 0L) return
        trTapAt = now
        svc.sendDebugLog("TR_TAP", "반응 ${now - trCardAt}ms | gps ${"%.5f".format(LocationTrackingService.currentLat)},${"%.5f".format(LocationTrackingService.currentLng)}")
    }
}
