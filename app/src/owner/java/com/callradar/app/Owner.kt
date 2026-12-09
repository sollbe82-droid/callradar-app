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
        try { tryOwnerAutoAccept(svc, allText) } catch (e: Exception) {}
        try { checkAirportCard(svc, allText) } catch (e: Exception) {}
    }
    fun onUberClick(svc: NaviIntentReceiver, clickedText: String) {
        if (clickedText.trim().startsWith("콜 수락")) try { trOnTap(svc) } catch (e: Exception) {}
    }
    fun testAction(ctx: Context, intent: Intent?): Boolean {
        when (intent?.action) {
            "com.callradar.app.OWNER_AUTO_ACCEPT" -> {
                if (UberReserveAlarm.isOwner(ctx)) ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit().putBoolean("owner_auto_accept", intent.getBooleanExtra("on", true)).apply()
                return true
            }
            "com.callradar.app.TEST_UBER_OFFER" -> { UberReserveAlarm.test(ctx.applicationContext); return true }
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
                for (root in svc.collectRoots(UBER)) for (lab in listOf("확인", "수락", "예약 수락")) {
                    root.findAccessibilityNodeInfosByText(lab).firstOrNull { it.text?.toString()?.trim() == lab }?.let {
                        if (clickUp(it)) { svc.sendDebugLog("AUTO_ACCEPT_CONFIRM", lab); autoAcceptWatchUntil = 0L; return }
                    }
                }
            }
            return
        }
        if (now - autoAcceptAt < 15_000L) return
        if (!allText.contains("수락") || !allText.contains("→")) return
        val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.KOREA).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date(now))
        val sameDay = p.getString("auto_accept_day", "") == day
        val cnt = if (sameDay) p.getInt("auto_accept_cnt", 0) else 0
        val farCnt = if (sameDay) p.getInt("auto_accept_far_cnt", 0) else 0
        /* [2026-12-09 대표] 공항(하루 3건) + 초장거리(대전 이하·부산 등, 140km 이상, 하루 1건 — 왕복이라 두 건은 못 뛴다). */
        val air = if (cnt < 3) findAirportCards(svc).firstOrNull() else null
        val far = if (air == null && farCnt < 1) findFarCards(svc).firstOrNull() else null
        val c = air ?: far ?: return
        if (clickUp(c.first)) {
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
    /** 우버 예약 목록에서 카드에 적힌 거리가 140km 이상인 카드(대전 이하 초장거리). 출발지는 가리지 않는다. */
    fun findFarCards(svc: NaviIntentReceiver): List<Pair<android.view.accessibility.AccessibilityNodeInfo, String>> {
        val out = mutableListOf<Pair<android.view.accessibility.AccessibilityNodeInfo, String>>()
        for (root in svc.collectRoots(UBER)) {
            for (btn in root.findAccessibilityNodeInfosByText("수락")) {
                if (btn.text?.toString()?.trim() != "수락") continue
                var card = btn.parent; var depth = 0; var cardText = ""
                while (card != null && depth < 5) {
                    val sb = StringBuilder(); nodeText(card, sb); cardText = sb.toString()
                    if (cardText.contains("→")) break
                    card = card.parent; depth++
                }
                if (cardText.split("→").size != 2) continue
                val km = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*km", RegexOption.IGNORE_CASE).findAll(cardText).mapNotNull { it.groupValues[1].toDoubleOrNull() }.maxOrNull() ?: continue
                if (km >= FAR_KM) out += btn to cardText
            }
        }
        return out
    }

    /** 우버 예약 목록에서 도착지가 인천공항(김포 제외)인 카드의 [수락 버튼, 카드 글자]. */
    fun findAirportCards(svc: NaviIntentReceiver): List<Pair<android.view.accessibility.AccessibilityNodeInfo, String>> {
        val out = mutableListOf<Pair<android.view.accessibility.AccessibilityNodeInfo, String>>()
        for (root in svc.collectRoots(UBER)) {
            for (btn in root.findAccessibilityNodeInfosByText("수락")) {
                if (btn.text?.toString()?.trim() != "수락") continue
                var card = btn.parent; var depth = 0; var cardText = ""
                while (card != null && depth < 5) {
                    val sb = StringBuilder(); nodeText(card, sb); cardText = sb.toString()
                    if (cardText.contains("→")) break
                    card = card.parent; depth++
                }
                if (cardText.split("→").size != 2) continue          // 카드 한 장 단위가 아니면 건너뛴다
                val dest = cardText.substringAfter("→")
                // [2026-12-09] '중산동'은 영종에도 고양 일산에도 있다 — 실측으로 일산 중산동 단거리가 공항으로 잡혔다. 동 이름만으로 판단하지 않는다.
                if (dest.contains("김포") || dest.contains("고양") || dest.contains("일산") || !AUTO_AIRPORT.containsMatchIn(dest)) continue
                // [2026-12-09 대표] 서울·경기 출발만. 인천(운서동·송도 등)에서 공항 가는 콜은 "너무 싸서" 뺀다.
                if (INCHEON_ORIGIN.containsMatchIn(cardText.substringBefore("→"))) continue
                out += btn to cardText
            }
        }
        return out
    }

    /** 장거리 예약 알림 직후, 우버 화면에 인천공항 카드가 보이면 알람(자동 수락이 켜져 있으면 그쪽이 처리). */
    fun checkAirportCard(svc: NaviIntentReceiver, allText: String) {
        if (System.currentTimeMillis() > UberReserveAlarm.airportCheckUntil) return
        if (!UberReserveAlarm.isOwner(svc)) return
        if (!allText.contains("수락") || !allText.contains("→")) return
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
