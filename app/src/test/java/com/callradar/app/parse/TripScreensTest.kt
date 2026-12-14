package com.callradar.app.parse

import com.callradar.app.parse.TripScreens.CancelAct
import com.callradar.app.parse.TripScreens.Ctx
import com.callradar.app.parse.TripScreens.Plat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/* 실제 화면 문구(디버그 로그 END_SCREEN·TR_CARD 등)와 사고 사례로 만든 시험.
 * 새 사고가 나면 그 화면을 여기에 한 줄 더한다. */
class TripScreensTest {
    private val min = 60_000L

    // 12/12 14:29:51 END_SCREEN 실측 — 우버 대기 홈
    private val uberHome = "홈 Uber Pro 다이아몬드 장소 검색 안전 도구 키트 운행 리스트 0 수입 동향 오프라인으로 전환할 수 없습니다 기본 설정 맞춤 추천 온라인 상태입니다 목차 오늘 중 수입 동향 보기 운행 명세서"
    // 12/12 13:29 TR_CARD 실측 — 공항 대기열 홈
    private val uberAirportQueue = "홈 11 | 15 장소 검색 안전 도구 키트 운행 리스트 0 수입 동향 오프라인으로 전환할 수 없습니다 기본 설정 맞춤 추천 ICN 공항 목차 긴 대기 시간 운행까지 30분 이상(예상) 요청 대기 중 차량 150대"

    @Test fun uber_homeAfterTrip_completes() = assertTrue(TripScreens.isCompletion(Plat.UBER, uberHome, Ctx(0, 10 * min, 0)))
    @Test fun uber_homeTooSoon_notCompletion() = assertFalse(TripScreens.isCompletion(Plat.UBER, uberHome, Ctx(0, 30_000, 0)))

    // #95438: 대기열 홈은 요금을 친 운행만 종료
    @Test fun uber_airportQueue_withTypedFare() = assertTrue(TripScreens.isCompletion(Plat.UBER, uberAirportQueue, Ctx(0, 12 * min, 12500)))
    @Test fun uber_airportQueue_noTypedFare() = assertFalse(TripScreens.isCompletion(Plat.UBER, uberAirportQueue, Ctx(0, 12 * min, 0)))

    // 진행 중 화면이 섞여 있으면 종료 아님
    @Test fun uber_activeScreen_notCompletion() =
        assertFalse(TripScreens.isCompletion(Plat.UBER, "$uberHome 미터 요금만 입력", Ctx(0, 10 * min, 9000)))

    @Test fun uber_riderRating() = assertTrue(TripScreens.isCompletion(Plat.UBER, "라이더를 평가해 주세요", Ctx(0, min, 0)))

    // 11/16: 카카오 직접결제 신버전 화면 — 띄어쓰기가 노드마다 끊겨도 잡는다
    @Test fun kakao_directPay_new() {
        assertTrue(TripScreens.isCompletion(Plat.KAKAO, "현장에서 직접 결제를 진행하셨나요? 직접 결제 콜 네, 받았어요", Ctx(0, min, 0)))
        assertTrue(TripScreens.isCompletion(Plat.KAKAO, "현장에서 직접결제를 진행 하셨나요?", Ctx(0, min, 0)))
    }
    // 직접결제 구버전/미터기 확인 화면은 금액이 잡혔을 때만(0원 마감 방지)
    @Test fun kakao_directPay_needsFare() {
        assertFalse(TripScreens.isCompletion(Plat.KAKAO, "손님이 직접결제 하셨나요? 미터기 요금 0 통행 요금 0 요금 입력", Ctx(0, min, 0)))
        assertTrue(TripScreens.isCompletion(Plat.KAKAO, "손님이 직접결제 하셨나요? 미터기 요금 15,300", Ctx(15300, min, 0)))
        assertFalse(TripScreens.isCompletion(Plat.KAKAO, "미터기 요금 확인", Ctx(0, min, 0)))
    }
    @Test fun kakao_autoPay() = assertTrue(TripScreens.isCompletion(Plat.KAKAO, "자동결제 완료 12,300원", Ctx(12300, min, 0)))

    @Test fun tmoney_variants() {
        assertTrue(TripScreens.isCompletion(Plat.TMONEY, "카드결제기에서 요금 결제를 진행해주세요", Ctx(0, min, 0)))
        assertTrue(TripScreens.isCompletion(Plat.TMONEY, "도착완료 미터기 지불", Ctx(0, min, 0)))
        assertFalse(TripScreens.isCompletion(Plat.TMONEY, "결제 요금", Ctx(0, min, 0)))
        // 12/14 #97352: 12/10 업데이트 후 티머니 종료 확인창
        assertTrue(TripScreens.isCompletion(Plat.TMONEY, "입력하신 요금이 맞습니까? 65,000원 미터기 요금 61,800원 통행 요금 3,200원 추가 요금 0원", Ctx(0, min, 0)))
    }

    // 대기화면 판정
    @Test fun idle() {
        assertTrue(TripScreens.isIdleScreen(Plat.KAKAO, "콜 대기 중 퇴근하기"))
        assertTrue(TripScreens.isIdleScreen(Plat.TMONEY, "콜 리스트"))
        assertFalse(TripScreens.isIdleScreen(Plat.TMONEY, "콜 리스트 목적지 길안내"))   // 운행 중 길안내가 같이 보이면 대기 아님
        assertFalse(TripScreens.isIdleScreen(Plat.UBER, "온라인 상태입니다"))          // 우버 홈은 취소 판정에 안 쓴다
    }

    // 08/31 의정부 74,600원: 10분 넘게 달린 운행은 대기화면을 봐도 지우지 않는다
    @Test fun cancel_lateTrip_kept() = assertEquals(CancelAct.KEEP_LATE, TripScreens.cancelDecision(true, false, 40 * min))
    @Test fun cancel_quick_deleted() = assertEquals(CancelAct.DELETE, TripScreens.cancelDecision(true, false, 90_000))
    @Test fun cancel_tooSoon_none() = assertEquals(CancelAct.NONE, TripScreens.cancelDecision(true, false, 3_000))
    @Test fun cancel_boarded_kept() = assertEquals(CancelAct.KEEP_BOARDED, TripScreens.cancelDecision(true, true, 5 * min))
    @Test fun cancel_notIdle_none() = assertEquals(CancelAct.NONE, TripScreens.cancelDecision(false, false, 5 * min))

    @Test fun platOf() {
        assertEquals(Plat.KAKAO, TripScreens.platOf("com.kakao.taxi.driver"))
        assertEquals(Plat.TMONEY, TripScreens.platOf("com.thinkware.inaviair.tmoney"))
        assertEquals(Plat.OTHER, TripScreens.platOf(null))
    }
}
