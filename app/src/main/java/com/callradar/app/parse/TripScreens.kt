package com.callradar.app.parse

/* ════════════════════════════════════════════════════════════════
 * [2026-12-14] 운행 종료·취소 화면 판정 — **순수 함수**로 떼어냈다.
 *
 *  왜: 운행이 지워지거나(08/31 의정부 74,600원), 0원으로 닫히거나(11/16 카카오 직접결제),
 *   남의 앱 화면이 내 운행을 닫던(103 기사) 사고가 전부 이 판정에서 났다.
 *   그런데 서비스 안에 상태 변수와 섞여 있어 시험할 수 없었다.
 *  여기서는 "이 화면이 종료인가 / 대기(취소)인가 / 지워도 되는가" 만 정한다.
 *  시험: src/test 의 TripScreensTest — 실제 화면 문구와 사고 사례.
 * ════════════════════════════════════════════════════════════════ */
object TripScreens {

    enum class Plat { UBER, TMONEY, KAKAO, OTHER }

    const val LATE_CANCEL_MS = 600_000L        // 10분 — 취소의 90.7%가 이 안에 일어난다(60일 872건 실측)

    fun platOf(pkg: String?): Plat = when (pkg) {
        "com.ubercab.driver" -> Plat.UBER
        "kr.co.tmoney.tia", "com.thinkware.inaviair.tmoney" -> Plat.TMONEY
        "com.kakao.taxi.driver" -> Plat.KAKAO
        else -> Plat.OTHER
    }

    /** 운행 중 이 화면이 보이면 '대기화면으로 돌아왔다' = 취소 후보. */
    fun isIdleScreen(plat: Plat, t: String): Boolean = when (plat) {
        Plat.TMONEY -> t.contains("콜 리스트") && !t.contains("출발지 길안내") && !t.contains("목적지 길안내") && !t.contains("승객 탑승")
        Plat.KAKAO -> t.contains("콜 대기") || t.contains("퇴근하기")
        else -> false
    }

    enum class CancelAct { NONE, KEEP_BOARDED, KEEP_LATE, DELETE }

    /** 대기화면을 봤을 때 운행을 어떻게 할지. 지우는 건 확실할 때만(정관 '지우는 건 확실할 때만'). */
    fun cancelDecision(idle: Boolean, boarded: Boolean, elapsedMs: Long): CancelAct {
        if (!idle) return CancelAct.NONE
        val minMs = if (boarded) 60_000L else 5_000L
        if (elapsedMs <= minMs) return CancelAct.NONE
        if (boarded) return CancelAct.KEEP_BOARDED
        if (elapsedMs > LATE_CANCEL_MS) return CancelAct.KEEP_LATE
        return CancelAct.DELETE
    }

    /** 종료 판정에 필요한, 화면 밖의 사실들. */
    data class Ctx(val fareOnScreen: Int, val tripAgeMs: Long, val typedFareThisTrip: Int)

    /** 이 화면이 운행 종료(완료) 화면인가. 화면이 그 트립을 만든 앱인지는 호출하는 쪽이 먼저 거른다. */
    fun isCompletion(plat: Plat, t: String, c: Ctx): Boolean = when (plat) {
        Plat.UBER -> t.contains("영수증") ||
            t.contains("결제 완료") || t.contains("운행이 완료") ||
            ((t.contains("운행 완료") || t.contains("운행완료")) && c.fareOnScreen > 0) ||
            ((t.contains("콜 완료") || t.contains("수금")) && c.fareOnScreen > 0) ||
            (t.contains("라이더") && t.contains("평가해 주세요")) ||
            // 우버 스톨 회복: 평가 없이 대기 홈('온라인 상태입니다')으로 복귀
            (t.contains("온라인 상태입니다") && t.contains("안전 도구 키트") && (t.contains("마지막 운행") || t.contains("수입 동향") || t.contains("오늘 중"))
                && notActiveUber(t) && c.tripAgeMs > 60_000L) ||
            // 12/12 #95438: 공항 대기열 홈 — 요금을 이미 친 운행만
            (t.contains("안전 도구 키트") && t.contains("요청 대기 중") &&
                (t.contains("ICN 공항") || t.contains("긴 대기 시간") || t.contains("공항 밖으로"))
                && notActiveUber(t) && c.typedFareThisTrip >= 3000 && c.tripAgeMs > 60_000L)
        Plat.TMONEY -> t.contains("자동결제 완료") ||
            // [2026-12-14 대표 #97352 공항→여의도, 플로팅이 안 닫혀 손으로 끔] 12/10 티머니 업데이트로
            //  끝에 "입력하신 요금이 맞습니까?" 확인창이 뜬다. 이 문구가 카카오 분기에만 있고 티머니 분기엔 없었다.
            t.contains("입력하신 요금이 맞습니까") ||
            t.contains("카드결제기에서 요금 결제") ||
            (t.contains("도착완료") && t.contains("미터기 지불")) ||
            (t.contains("결제 요금") && c.fareOnScreen > 0)
        else -> t.contains("자동결제 완료") ||
            (t.contains("결제 요금") && c.fareOnScreen > 0) ||
            t.contains("입력하신 요금이 맞습니까") ||
            t.contains("탑승한 손님은 어떠셨나요") ||
            // 직접결제 화면은 금액을 넣기 전에도 뜬다 → 금액이 잡혔을 때만(0원 마감 방지)
            (t.contains("손님이 직접결제 하셨나요") && c.fareOnScreen > 0) ||
            t.replace(" ", "").let { ns ->
                ns.contains("직접결제를진행하셨나요") || ns.contains("직접결제콜") || ns.contains("네,받았어요") ||
                    (ns.contains("미터기요금확인") && c.fareOnScreen > 0)
            }
    }

    private fun notActiveUber(t: String) =
        !t.contains("미터 요금만 입력") && !t.contains("승객 탑승") && !t.contains("운행 시작") && !t.contains("요금 입력하기")
}
