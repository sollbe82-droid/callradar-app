package com.callradar.app.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/* 기사들이 실제로 본 우버 화면(디버그 로그·대표 캡처)으로 만든 시험.
 * 새로 깨진 화면을 찾으면 **여기에 한 줄 더한다** — 그래야 같은 사고가 다시 안 난다. */
class UberFareTest {

    // 12/02 대표 캡처: 통행료 라벨이 보이는 화면, 미터 50,500 입력 완료
    private val tollLabelScreen = listOf("미터 요금만 입력", "50,500", "₩", "통행료 및 기타 부과 비용", "+₩3,200",
        "1개 항목이 최종 금액에 자동으로 추가됩니다", "자세히 보기", "최종 금액", "₩53,700", "확인하고 계속하기")

    @Test fun meterScreen_withTollLabel() {
        val r = UberFare.readMeterScreen(tollLabelScreen)!!
        assertEquals(50500, r.meter); assertEquals(53700, r.final); assertEquals(3200, r.labelToll)
        val s = UberFare.split(r.meter, r.final, r.labelToll)!!
        assertEquals(3200, s.toll); assertEquals(0, s.promo)
    }

    // 12/02: 미터칸이 아직 0 인 프레임 — 통행료 3,200 이 미터로 잡히면 안 된다
    @Test fun meterScreen_beforeTyping_tollNotMeter() {
        val r = UberFare.readMeterScreen(listOf("미터 요금만 입력", "₩0", "통행료 및 기타 부과 비용", "+₩3,200",
            "1개 항목이 최종 금액에 자동으로 추가됩니다", "자세히 보기", "최종 금액", "₩3,200", "확인하고 계속하기"))!!
        assertEquals(0, r.meter)
    }

    // 12/12 #95464: 키패드가 통행료 줄을 가렸다 — 라벨 없이 미터·최종만 보인다
    @Test fun typed_tollHiddenByKeypad() {
        assertEquals(3200 to 0, UberFare.typedExtras(listOf("미터 요금만 입력", "5,050", "₩", "콘텐츠 삭제", "자동 결제", "닫기", "최종 금액", "₩8,250")))
        assertEquals(3200 to 0, UberFare.typedExtras(listOf("미터 요금만 입력", "50,500", "₩", "콘텐츠 삭제", "자동 결제", "닫기", "최종 금액", "₩53,700")))
    }

    // 12/08 실측 UBER_FINAL: 치는 중간(630)·0 이어도 차액은 통행료다
    @Test fun typed_partialMeter() {
        assertEquals(3200 to 0, UberFare.typedExtras(listOf("미터 요금만 입력", "630", "₩", "콘텐츠 삭제", "자동 결제", "닫기", "최종 금액", "₩3,830", "🏆 가맹 전용 콜 🏆 운행 완료")))
        assertEquals(3200 to 0, UberFare.typedExtras(listOf("미터 요금만 입력", "₩", "0", "자동 결제", "닫기", "최종 금액", "₩3,200", "🏆 가맹 전용 콜 🏆 운행 완료")))
    }

    // 11/25: "해당 경로에는 통행료가 발생하지 않았습니다"
    @Test fun noTollSentence() {
        val l = listOf("미터 요금만 입력", "6,400", "₩", "콘텐츠 삭제", "자동 결제", "해당 경로에는 통행료가 발생하지 않았습니다", "닫기", "🤩 호출료 콜 🤩 운행 완료")
        val r = UberFare.readMeterScreen(l)!!
        assertEquals(6400, r.meter); assertEquals(0, r.labelToll); assertEquals(false, r.tollWordButNoAmount)
        assertEquals(0 to 0, UberFare.typedExtras(l))
    }

    // 12/13 전표 19:46: 미터 7,300 / 최종 10,300 → 호출료 3,000 (수입이지 통행료가 아니다)
    @Test fun callFee() {
        assertEquals(0 to 3000, UberFare.typedExtras(listOf("미터 요금만 입력", "7,300", "₩", "자동 결제", "최종 금액", "₩10,300")))
        assertEquals(UberFare.Split(0, 3000, "호출료=3000"), UberFare.split(7300, 10300, 0))
    }

    // 11/30 예약콜: 미터 8,500 / 최종 18,500 → 예약 10,000
    @Test fun reservationBonus() { assertEquals(0, UberFare.split(8500, 18500, 0)!!.toll); assertEquals(10000, UberFare.split(8500, 18500, 0)!!.promo) }

    // 라벨 통행료 + 호출료가 같이 붙은 경우
    @Test fun labelTollPlusCallFee() { assertEquals(UberFare.Split(3200, 3000, "라벨통행료=3200+호출료=3000"), UberFare.split(50500, 56700, 3200)) }

    // 11/26 #79138: 최종 금액(미터+통행료)을 미터로 잡으면 안 된다
    @Test fun finalNotTakenAsMeter() {
        val r = UberFare.readMeterScreen(listOf("미터 요금만 입력", "39,600", "₩", "자동 결제", "최종 금액", "₩41,800"))!!
        assertEquals(39600, r.meter); assertEquals(41800, r.final)
        assertEquals(2200, UberFare.split(r.meter, r.final, r.labelToll)!!.toll)
    }

    // 11/23: 금액 경고창 — 미터 라벨이 없으면 여기서는 0 (서비스가 다른 경로로 읽는다)
    @Test fun warnDialog() {
        val r = UberFare.readMeterScreen(listOf("닫기", "요금을 확인해 주세요", "입력된 요금 ₩10,000이 예상보다 높은 것으로 확인됩니다.", "금액 수정", "확인하고 계속하기"))
        assertNotNull(r); assertEquals(0, r!!.meter)
    }

    @Test fun notMeterScreen() { assertNull(UberFare.readMeterScreen(listOf("홈", "온라인 상태입니다", "오늘 중"))) }

    // 12/10 티머니 확인창: 합계만 읽어 통행료가 매출에 섞였던 것
    @Test fun confirmBreakdown() {
        assertEquals(Triple(61800, 3200, 0), UberFare.confirmBreakdown("입력하신 요금이 맞습니까? 65,000원 미터기 요금 61,800원 통행 요금 3,200원 추가 요금 0원"))
        assertNull(UberFare.confirmBreakdown("입력하신 요금이 맞습니까? 65,000원 미터기 요금 61,800원 통행 요금 3,000원"))
    }

    @Test fun floor() { assertEquals(0, UberFare.floor(2150)); assertEquals(21500, UberFare.floor(21500)) }
}
