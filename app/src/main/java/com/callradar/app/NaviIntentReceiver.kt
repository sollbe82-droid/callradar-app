// ===== NaviIntentReceiver v3.1x2 (2026-07-10) =====
// v3.1x2: ①우버 미터입력 화면 통행료 제외 (라벨 다음 첫 금액=미터요금), FARE_CACHE 원문 동봉
//         ②타임아웃 90분→6시간 (장거리+네비전환 시 유령트립 방지, 마감 시 캐시요금 사용)
// v3.1x: ①우버 요금 허용목록(isUberFareScreen) - 사진 확인된 두 화면에서만 요금 인식
//           (홈/지도/평가 상단의 오늘 누적수입 ₩104,848 등을 요금으로 잡던 버그)
//        ②카카오 "손님이 직접결제 하셨나요" 화면은 요금>0 일 때만 완료
//           (미터기 미연동 기사는 0원 상태로 떠서 0원 마감되던 버그)
//        ③운행 중 플랫폼 전환 금지 (FORCE_END 제거)
//           (카카오T+티머니고 동시 실행 시 트립이 쪼개지고 금액 유실되던 버그)
//        ④activeTripId 공유상태 - 택시투데이 알림이 "플랫폼콜 진행중인지"로 판단
//           (알림이 TRIP_END보다 먼저 와서 정상 카카오콜 금액을 길빵이 가져가던 버그)
// v3.1w: 우버 "미터 요금만 입력" 화면에서 요금 캐싱 → 자동결제(수금화면 없음) 요금 검출
// v3.1v: ①즉시취소 감지(미탑승 시 60초→5초) - 유령트립 생성 차단
//        ②finalizeCurrentTrip에 ended_at 전송 - 정상종료 표시(택시투데이 매칭 근거)
//        ③버전문자열 v3.1→v3.1v (로그 혼란 해결)
// v3.1u: 우버 신버전 직접결제 대응 - 버튼 "운행완료"→"콜 완료" 변경, "수금" 확인화면 추가 감지
// v3.1t: 우버 "최종 금액"(예상치) 제거 - 입력후 화면(₩10600+운행완료)에서 실제요금만 잡기
// v3.1s: 우버 평가화면/홈화면 누적수입(홈 ₩34200 오늘)을 요금으로 오인하던 버그 수정 - 평가화면 파싱 스킵
// v3.1r: 통행요금 줄 파싱 제외 (미터기/결제요금만) - 통행요금 혼선 방지
// v3.1q: 카카오 금액파싱 개선 - 결제요금/미터기요금 뒤 "원" 없어도 매칭(접근성 노드분리 대응), 금액캐싱 전플랫폼 확대
// v3.1o: extractFare에서 거리(m/km)·시간(분) 제거 → 우버 103362m를 요금으로 오인하던 버그 해결 (금액캐싱도 정상화)
// v3.1n: 탑승감지 3플랫폼 확대 - 클릭(카카오/티머니) + 화면텍스트(우버 탑승완료/승객탑승)
// v3.1l: 이전 확정본
package com.callradar.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

class NaviIntentReceiver : AccessibilityService() {

    companion object {
        private const val TAG = "CallRadar"
        private const val KAKAO_TAXI = "com.kakao.taxi.driver"
        private const val UBER = "com.ubercab.driver"
        private const val TMONEYGO = "kr.co.tmoney.tia"
        private const val TMONEYGO_NAVI = "com.thinkware.inaviair.tmoney"
        private val TAXI_APPS = setOf(KAKAO_TAXI, UBER, TMONEYGO, TMONEYGO_NAVI)
        private val PLATFORM_NAMES = mapOf(
            KAKAO_TAXI to "카카오T", UBER to "우버",
            TMONEYGO to "티머니고", TMONEYGO_NAVI to "티머니고"
        )
        private val SERVER_URL: String get() = com.callradar.app.Endpoint.base
        private val FARE_PATTERNS = listOf(
            Regex("결제\\s*요금\\s*[：:]?\\s*([0-9,]+)"),
            Regex("미터기\\s*요금\\s*[：:]?\\s*([0-9,]+)"),
            Regex("총\\s*요금\\s*[：:]?\\s*([0-9,]+)"),
            Regex("₩\\s*([0-9,]+)"),
            Regex("([0-9,]{4,})\\s*원")
        )
        /** [v3.1x3] 현행 우버 요금화면의 미터요금. "미터기 요금 101,040" / "미터기 요금 30,900원" 둘 다. */
        private val UBER_METER_FARE = Regex("미터기\\s*요금\\s*[：:]?\\s*([0-9,]+)")
        private const val MAX_TRIP_DURATION = 21600000L  // 6시간 (장거리+정체+네비전환 대응)
        /** 이 시간을 넘겨 달린 트립은 대기화면이 보여도 **취소로 보지 않는다**.
         *  서버 실측(60일 872건): 진짜 콜취소의 90.7%가 10분 안에 일어난다. 뒤 꼬리 9.3%는 오탐이었다. */
        private const val LATE_CANCEL_MS = 600000L       // 10분
        /** 생존 흔적 기록 간격. 이벤트마다 prefs 를 쓰면 I/O 가 폭주한다. */
        private const val ALIVE_WRITE_INTERVAL = 5 * 60 * 1000L
        private const val DEST_UPDATE_INTERVAL = 30000L

        // [v3.1x] 택시투데이 알림 서비스가 참조하는 "현재 진행 중인 플랫폼 콜" 상태
        //  - activeTripId > 0  : 플랫폼 콜 진행 중 → 결제 알림은 그 트립 것
        //  - activeTripId <= 0 : 플랫폼 콜 없음 → 결제 알림은 길빵/예약
        // 대기시간 길이와 무관. ended_at/시간창에 의존하지 않음.
        @Volatile var activeTripId: Int = -1
        /* [2026-12-09 유저 1412] 자동 운행이 끝난 시각. 플로팅이 "끝내려던 탭"을 새 수동 운행으로 오인하지 않게 본다. */
        @Volatile var lastAutoEndAt: Long = 0L
        @Volatile var activeTripStartedAt: Long = 0L
        // [궤적 실차/공차] 자동기록 트립에서 손님 탑승 상태. WorkSessionService가 읽어 GPS점을 실차(true)/공차로 태깅.
        //   activeTripId>0 && autoBoarded=true 인 구간만 실차. (드라이브 투 픽업·트립간 이동은 공차)
        @Volatile var autoBoarded: Boolean = false
        // [유저592] 우버 결제수단 — 완료 화면에서 판정한 값을 마감 때 함께 전송.
        //  "자동 결제" 배지가 보이면 auto, "미터 요금만 입력" 흐름이면 기사 수령(card/현금).
        @Volatile var uberPayType: String? = null
        // [v53 #124] 플로팅 배지에서 수동 취소를 걸 수 있도록 서비스 인스턴스 참조.
        @Volatile var instance: NaviIntentReceiver? = null
    }

    private var lastPlatform = "알수없음"
    private var lastNaviApp = ""
    private var lastSentDest = ""
    private var lastSentTime = 0L
    private var lastTriggerTime = 0L
    @Volatile private var lastTripId = -1
    // [티머니 취소] '승객 신고 사유' 창을 본 시각. [신고] 클릭이 이 창의 것인지 판단하는 데 쓴다.
    @Volatile private var cancelDialogSeenAt = 0L
    private var lastTaxiPlatform = "카카오T"
    private var tripPlatform = ""  // 현재 트립이 시작된 플랫폼
    private var lastDetectedFare = 0  // 우버 금액 캐싱
    private var lastUberWrittenFare = 0  // [우버0원수정] 요금 본 순간 서버에 쓴 값 추적(중복 PUT 방지)
    @Volatile private var tripStartedAt = 0L
    @Volatile private var passengerBoarded = false  // 손님 탑승 여부 - true면 장거리/정체여도 취소 안함

    /** 위 판정을 트립당 한 번만 로그로 남기기 위한 표시(프레임마다 찍히면 로그가 폭주한다). */
    @Volatile private var cancelSkipTripId = -1
    @Volatile private var lastAliveWrite = 0L   // 생존 흔적을 마지막으로 쓴 시각(메모리 캐시)
    @Volatile private var lastTollTripId = -1  // [v57] 통행료 중복기록 방지 — 트립당 1회만
    @Volatile private var lastPromoTripId = -1 // [2026-11-15] 호출료 중복기록 방지 — 트립당 1회만
    /* ★★ [2026-11-24] 우버 **호출료 콜 배지**를 본 시각. 0 이면 못 봤다는 뜻이다.
     *  배차 화면이 트립 생성보다 먼저 지나가므로 여기 들고 있다가 트립이 생기면 찍는다.
     *  10분이 지나면 버린다 — 콜이 취소돼 트립이 안 생긴 경우 다음 콜에 묻어가면 안 된다. */
    @Volatile private var callFeeBadgeAt = 0L
    @Volatile private var lastCallFeeFlagTripId = -1   // 트립당 1회만 표시
    // 우버는 통행료를 '미터 요금만 입력' 화면에 띄우고, 그 화면은 종료 신호보다 먼저 지나간다.
    //  본 순간 여기 담아뒀다가 마감할 때 쓴다. 새 운행이 시작되면 0으로 되돌린다.
    @Volatile private var pendingToll = 0
    @Volatile private var lastTypedScanAt = 0L   // [2026-11-27] 타이핑 중 화면 스캔 간격 제한(2초)
    /** [2026-11-15] 우버 호출료(가맹 콜). 통행료와 **별개**이고 이쪽은 수입이다. */
    @Volatile private var pendingPromo = 0
    @Volatile private var boardedAtSent = false  // [#4 실차율] 탑승 순간 boarded_at 1회 전송했는지(근접 픽업도 실차시간 정확)
    @Volatile private var carryBoardToNextTrip = false  // [R1] 유령트립 마감 후 이어진 새 트립에 탑승상태 이어주기
    @Volatile private var forceNewTripOnNextScan = false // [R1] 새 탑승 감지 → 다음 스캔에서 유령 마감+새 트립(기존 force-end 경로 재사용, 레이스 방지)
    @Volatile private var originRestamped = false    // [정확도] 탑승 순간 출발지를 픽업지점으로 1회 재설정했는지
    /* ★★ [2026-11-30] 픽업(공차) 구간 — 대표 지적:
     *  "콜 잡아서 픽업하는 거리 그것도 탐지가 되잖아. 몇 킬로 내에서 콜이 떴고
     *   몇 킬로 이동을 했는지도 알 수 있는데 왜 이런 것들은 잡질 않는 거야?"
     *
     *  우버는 **화면에 숫자로 띄워준다.** 14일 로그 실측(END_SCREEN 안에 섞여 있었다):
     *    "운행 플래너 / 3분 / 0.7km / 정화님 픽업"
     *    "운행 플래너 / 0분 / 0km / 郁崴님 픽업"   ← 픽업 지점 도착
     *  읽고 있었는데 쓰지 않고 버렸다.
     *
     *  ★ 최대값을 쓴다. 픽업에 가까워질수록 숫자가 0 으로 줄어든다 —
     *    마지막 값을 쓰면 전부 0km 가 되고, 배차 순간 값이 '콜이 뜬 거리'다.
     *    화면 스캔이 매 프레임 오는 게 아니라 배차 직후를 놓칠 수 있으므로
     *    '처음 본 값'보다 '본 값 중 최대'가 안전하다. */
    @Volatile private var pickupKmMax = -1.0
    @Volatile private var pickupMinMax = -1
    @Volatile private var pickupHintSeen = false   // 「○○님 픽업」을 본 적 있나(= 픽업 가는 중이었다)
    @Volatile private var pickupTripId = -1        // 어느 트립의 픽업인지(연속배차에서 섞이지 않게)
    @Volatile private var pickupLogged = 0         // 픽업 화면 로그를 트립당 몇 번 남겼나(최대 3)
    @Volatile private var pickupGoneLogged = false // PICKUP_GONE 을 이 트립에서 이미 보냈나(1회 제한)
    /* [2026-12-03] 우버 콜 수락 지점 — "○○님 픽업"이 처음 뜬 순간의 GPS. 우버는 탑승 때 운행이 생겨서
     *  그때 GPS 를 수락 지점으로 쓰면 픽업 지점과 같아진다(3.5.4 우버 49건 전부 50m 이내). */
    @Volatile private var uberCallLat = 0.0
    @Volatile private var uberCallLng = 0.0
    @Volatile private var uberCallAt = 0L
    @Volatile private var nearPickupSentTrip = -1   // 120m 이내 탑승 — 픽업 기록만 따로 보낸 운행
    @Volatile private var pickupSeenAt = 0L        // 픽업 안내를 마지막으로 본 시각(트립에 인계할 때 신선도 확인)

    /** 콜을 수락한 순간의 위치. origin 을 픽업지점으로 덮어쓰기 **전**의 값. */
    @Volatile private var callLat = 0.0
    @Volatile private var callLng = 0.0
    // [#4116 미터기 수정결제] 마감 직후 '최종 확인 금액'이 다르게 뜨면 갱신하기 위해 최근 마감 트립을 잠깐 기억.
    @Volatile private var recentFinalTripId = -1
    @Volatile private var recentFinalFare = 0
    @Volatile private var recentFinalAt = 0L
    /* ★ [2026-12-06] 카카오 자동결제 0원 이어받기.
     *  '운행 완료'를 누른 순간엔 요금이 화면에 없어 0원으로 마감되고, 뒤이어 뜨는 '자동결제 완료' 화면이
     *  300초 복구창으로 금액을 채운다(7일 302건 중 234건). 그런데 **다음 콜을 바로 잡으면 새 운행 시작이
     *  복구창을 닫아 68건(22%)이 0원으로 남았다.**
     *  다음 손님이 **아직 안 탔다면** 그 사이에 뜨는 '자동결제 완료' 금액은 직전 운행 것일 수밖에 없다
     *  (새 운행의 자동결제 화면은 탑승·운행 뒤에야 뜬다). 그래서 탑승 전까지만 직전 0원 운행에 붙인다. */
    @Volatile private var carryZeroTripId = -1
    @Volatile private var carryZeroAt = 0L
    @Volatile private var recentFinalPlat = ""
    @Volatile private var tripDestUpdateInFlight = false
    // [v50 화면주소] 네비 헤더에서 긁은 실제 주소(POI/도로명). GPS 지오코딩보다 정확 → 우선 사용.
    //   탑승 전 화면 = 픽업(출발) 주소, 탑승 후 화면 = 목적지 주소.
    @Volatile private var screenAddrPickup = ""
    @Volatile private var screenAddrDest = ""
    @Volatile private var lastLoggedScreenAddr = ""
    @Volatile private var lastLocalTripId = -1L
    // [v100 우버 연속배차] 미터 입력창이 떠 있는 동안은 새 트립을 만들지 않는다.
    //  그 창은 2초 안에 여러 번 다시 그려져서, 마감 직후 같은 자리에 헛 트립이 생긴다.
    @Volatile private var uberMeterScreenUntil = 0L
    /* [v3.1x5 / 2026-11-01] 우버 종료 직후 **같은 자리에서 트립이 한 번 더 생기는** 문제.
     *  실측(영진 폰 7일): TRIP_END 뒤 2~28초 만에 새 TRIP_START 가 5회, 그중 우버 2건은
     *  대표가 직접 지웠다(#57281 둑실동, #57957 독산동 — 둘 다 TRIP_END 0원 = 앱결제 콜).
     *  원인: 앱결제 콜을 마치면 화면이 내비/홈으로 돌아가는데 거기에 '요금 입력하기' 버튼이
     *  그대로 남아 있다. 그 글자 하나가 '활성 콜 화면'으로 판정돼 새 트립을 만든다.
     *  고치는 방식: 끝난 자리·시각을 기억해 두고, **같은 자리(200m)에서 90초 안에**
     *  '요금 입력하기'만으로 들어온 시작은 무시한다. 탑승·운행시작 같은 확실한 신호나
     *  기사가 이동한 뒤의 시작은 그대로 통과시킨다 — 연속배차를 막지 않기 위해서다. */
    @Volatile private var lastStopLogKey = ""   // [2026-12-07] UBER_STOP_SEEN 중복 방지
    @Volatile private var lastUberProbeAt = 0L   // [v3.2.0] UBER_SCREEN 진단 로그 쿨다운
    @Volatile private var lastTmoneyProbeAt = 0L // [v3.2.4] TMONEY_SCREEN 진단 로그 쿨다운
    @Volatile private var lastTypeLogAt = 0L     // [v3.2.7] UBER_TYPED 로그 쿨다운(타이핑은 글자마다 온다)
    /* [2026-11-22 우버 이어타기] 같은 운행에서 요금 입력이 **또** 들어오면 앞 손님은 이미 내렸다. */
    @Volatile private var uberTypedAt = 0L
    /* [2026-12-03] 이어타기 새 손님 운행 — 생성 중에 들어오는 타이핑을 붙잡아 둔다(아래 UBER_CARRY 참조). */
    @Volatile private var carryPendingFare = 0
    @Volatile private var carryStartAt = 0L
    @Volatile private var uberTypedTrip = -1
    @Volatile private var uberTypedFare = 0
    /** [2026-11-16] 우버 요금칸을 마지막으로 친 시각. 마감이 이 직후면 '치다 만 값'이다. */
    /** 입력이 끝났다고 보는 간격. 이보다 빨리 마감되면 중간값으로 간주한다. */
    @Volatile private var lastPromoProbeAt = 0L  // [2026-11-13] UBER_PROMO_PROBE 로그 쿨다운
    /** [2026-11-14] 마지막 역지오코딩이 알려준 시(市). 운행에 실어 보낸다(거점 비교의 재료). */
    @Volatile private var lastGeoCity: String? = null
    @Volatile private var lastEndAt = 0L
    @Volatile private var lastEndLat = 0.0
    @Volatile private var lastEndLng = 0.0
    @Volatile private var isProcessingTaxiScreen = false
    @Volatile private var isSendingTrip = false
    private var clickHandledUntil = 0L
    private var originLat = 0.0
    private var originLng = 0.0
    private val TRIGGER_COOLDOWN = 1000L
    /** 운행이 이미 열려 있을 때의 쿨다운. 그때 기다리는 건 종료 신호뿐이라 3초면 충분하다. */
    private val TRIGGER_COOLDOWN_BUSY = 3000L
    /** 대기 중(운행 없음) 쿨다운. 운행 시작은 전부 클릭으로 잡히므로 화면을 자주 볼 이유가 없다. */
    private val TRIGGER_COOLDOWN_IDLE = 2000L
    private val CLICK_SUPPRESS_WINDOW = 2000L
    /** 목적지 갱신 타이머를 끊는 운행 시간 상한. 이걸 넘기면 완료 감지를 못 한 운행이다. */
    private val DEST_UPDATE_MAX_MS = 4L * 60 * 60 * 1000
    /** 직전에 보낸 좌표에서 이만큼은 움직여야 다시 보낸다. 주차된 차의 반복 전송을 막는다. */
    private val DEST_UPDATE_MIN_MOVE_M = 150.0
    @Volatile private var lastDestPutLat = 0.0
    @Volatile private var lastDestPutLng = 0.0

    /* 목적지 자동 갱신 타이머
     *
     * ★★ [재시도 폭주] 2026-10-06 실측으로 찾은 결함. 예전 조건은 `lastTripId > 0` 하나였고
     *   거기서 끝없이 스스로 재예약했다. 완료가 감지되지 않은 트립(=미완성 트립)은
     *   lastTripId 가 영원히 양수로 남으므로, 이 타이머가 **한 교대 내내 30초마다 PUT** 했다.
     *
     *   운영 계측(/api/health/anomalies token_blocked, 44.1시간):
     *     PUT /api/trips/38553  938회  = 938 x 30초 = 7.8시간
     *     PUT /api/trips/38178  793회  = 6.6시간
     *     PUT /api/trips/38190  750회  = 6.25시간
     *     PUT /api/trips/37430  728회  = 6.1시간
     *   트립 4개가 44시간에 3,209 요청을 만들었다. 0.1 CPU 서버가 이걸 받고 있었고,
     *   느려서 재시도하고 재시도해서 느려지는 쪽으로 서로를 밀고 있었다
     *   (/api/trips/manual p95 4.5초, /api/return-outlook p50 4.4초).
     *
     *   그물 두 개를 건다:
     *     ① 시간 상한 — 한 운행이 4시간을 넘으면 타이머를 끊는다. 플로팅 쪽은 이미
     *        3시간을 '비정상 장시간 = 깜빡 잊고 안 끔'으로 보고 기록을 버린다. 여기선
     *        기록은 살리되(도착지는 마지막 갱신값으로 남는다) 갱신만 멈춘다.
     *     ② 안 움직였으면 안 보낸다 — 직전에 보낸 좌표에서 150m 이내면 건너뛴다.
     *        주차해 둔 차가 같은 좌표를 30초마다 다시 보내는 것이 대부분이었다.
     *   ★ ①에 걸려 멈추는 것은 '정상 완료'가 아니다. 그래서 끊을 때 로그를 남긴다 -
     *     이 줄이 자주 보이면 완료 감지 쪽을 봐야 한다는 신호다. */
    private val destUpdateHandler = Handler(Looper.getMainLooper())
    private val destUpdateRunnable = object : Runnable {
        override fun run() {
            if (lastTripId <= 0 || tripStartedAt <= 0) return
            val ran = System.currentTimeMillis() - tripStartedAt
            if (ran > DEST_UPDATE_MAX_MS) {
                Log.w(TAG, "⏱️ 목적지 갱신 타이머 상한 도달 (#$lastTripId, ${ran / 60000}분) — 중지. 완료 감지를 못 한 운행이다")
                sendDebugLog("DEST_TIMER_CAP", "#$lastTripId | ${ran / 60000}분 | 완료 미감지로 갱신 중단")
                return   // 재예약하지 않는다
            }
            val lat = LocationTrackingService.currentLat
            val lng = LocationTrackingService.currentLng
            if (lat != 0.0 || lng != 0.0) {
                val dist = distanceMeters(originLat, originLng, lat, lng)
                val moved = if (lastDestPutLat == 0.0 && lastDestPutLng == 0.0) Double.MAX_VALUE
                            else distanceMeters(lastDestPutLat, lastDestPutLng, lat, lng)
                if (dist > 300 && moved >= DEST_UPDATE_MIN_MOVE_M) {
                    Log.d(TAG, "⏱️ 타이머 목적지 갱신 (출발지에서 ${dist.toInt()}m, 직전전송에서 ${if (moved == Double.MAX_VALUE) 0 else moved.toInt()}m)")
                    lastDestPutLat = lat; lastDestPutLng = lng
                    refreshTripDestination(lastTripId, lat, lng)
                }
            }
            destUpdateHandler.postDelayed(this, DEST_UPDATE_INTERVAL)
        }
    }

    private fun startDestUpdateTimer() {
        destUpdateHandler.removeCallbacks(destUpdateRunnable)
        lastDestPutLat = 0.0; lastDestPutLng = 0.0   // 새 운행 — 직전전송 위치를 비운다(첫 갱신은 거리조건 없이 통과)
        destUpdateHandler.postDelayed(destUpdateRunnable, DEST_UPDATE_INTERVAL)
        Log.d(TAG, "⏱️ 목적지 갱신 타이머 시작 (${DEST_UPDATE_INTERVAL/1000}초 간격)")
    }

    private fun stopDestUpdateTimer() {
        destUpdateHandler.removeCallbacks(destUpdateRunnable)
        Log.d(TAG, "⏱️ 목적지 갱신 타이머 중지")
    }

    private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = Math.sin(dLat/2)*Math.sin(dLat/2) + Math.cos(Math.toRadians(lat1))*Math.cos(Math.toRadians(lat2))*Math.sin(dLng/2)*Math.sin(dLng/2)
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1-a))
    }

    // [v3.1 추가] 디버그 로그 서버 전송
    private fun sendDebugLog(event: String, detail: String) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply {
                    put("user_id", userId)
                    put("event", event)
                    put("detail", detail)
                }
                val conn = (URL("$SERVER_URL/api/debug/log").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 5000; readTimeout = 5000
                }
                conn.outputStream.write(json.toString().toByteArray())
                conn.responseCode
                conn.disconnect()
            } catch (e: Exception) { /* 무시 */ }
        }.start()
    }

    override fun onServiceConnected() {
        /* [서버 주소 확정] 이 경로는 MainActivity 없이 깨어난다(부팅·알람·접근성·알림).
         *  여기서 안 부르면 이 진입점의 요청이 기본값(운영)으로 나가 검증 환경이 무의미해진다. */
        com.callradar.app.Endpoint.init(this)
        instance = this   // [v53 #124] 플로팅 수동취소용 인스턴스 등록
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                        AccessibilityEvent.TYPE_VIEW_CLICKED or
                        /* [v3.2.7] 타이핑 이벤트. res/xml 쪽엔 선언돼 있는데 여기서 덮어쓰며 빠져 있었다.
                         *  카카오는 미터기 연동이라 완성된 금액이 한 번에 뜨지만, 우버는 기사가 손으로 친다.
                         *  그래서 우버는 '마지막으로 친 값'을 잡아야 하는데, 화면 스냅샷만 보면
                         *  마지막 프레임을 놓치는 순간 중간값이 굳거나 0원이 된다(유저#833 2,150원 사고).
                         *  텍스트 변경 이벤트는 값이 바뀔 때마다 오므로 최종값을 확실히 받는다. */
                        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            packageNames = TAXI_APPS.toTypedArray()
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            /* [2026-11-13 배터리] 100ms → 250ms.
             *  이 값은 "시스템이 이벤트를 얼마나 자주 보내줄 것인가"다. 100ms 면 초당 10번인데
             *  우리는 아래 쿨다운으로 초당 1번만 쓴다 — 9번은 받아서 버린다.
             *  그런데 그 이벤트를 **만들어 보내는 비용은 대상 앱(카카오·우버) 프로세스**에서 난다.
             *  유저 제보 "콜레이더를 쓰면 배터리가 빨리 닳는데 순위엔 카카오·우버가 뜬다"가 이 구조다.
             *  [안전 마진] 250 → 150. 위험은 딱 하나, 우버 요금칸 **타이핑**이다.
             *  마지막 글자를 치고 그 간격 안에 완료를 누르면 최종값 이벤트를 못 받는다.
             *  효과의 대부분은 아래 쿨다운(트리 전체 재귀 순회)에서 나오고 이쪽은 보너스다 —
             *  이득이 작은 쪽에서 위험을 질 이유가 없다. 150 이어도 이벤트는 1/3 준다. */
            notificationTimeout = 150
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val appVer = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        sendDebugLog("SERVICE", "v3.1x2 연결됨 | 앱 $appVer")
        reportPreviousOutage()   // ★ 직전 세션이 '설정 꺼짐'이었나 '프로세스 사망'이었나를 여기서 보고
        // [103-2] 업데이트·강제종료로 프로세스가 죽었다면 진행 중이던 운행을 먼저 이어받는다.
        //  이걸 아래 '재연결 복구 스캔'보다 먼저 해야 한다 — 그 스캔은 activeTripId<=0 이면
        //  운행을 '새 콜'로 보고 새로 만들어버려서, 기록이 갈리고 출발지가 도중부터 찍힌다.
        restoreTripState()
        /* ★ [2026-12-02] 깨우기 알람을 건다. 접근성이 붙은 지금이 거는 자리다 —
         *  이 서비스가 죽어도 알람은 AlarmManager 에 남아 15분 뒤 프로세스를 깨운다.
         *  막는 장치가 아니라 **죽어 있던 시간을 줄이는** 장치다(평균 469분 → 최대 15분 목표). */
        try { if (AccKeepAlive.wanted(this)) AccKeepAlive.schedule(this) } catch (e: Exception) {}
        try { com.callradar.app.ReserveAlert.rearm(this) } catch (e: Exception) {}   // 재부팅으로 지워진 예약 알람 다시 걸기
        /* ★ [2026-12-07] 토큰을 서비스에서도 불러온다.
         *  Auth.load 는 MainActivity 에서만 불렸다. 재부팅·프로세스 재시작으로 **앱을 안 열고 서비스만 살아나면
         *  토큰이 null** 이라, 그날 자동기록 요청이 전부 무토큰으로 나갔다(최신 3.5.7 기사도 무토큰으로 잡힌 이유).
         *  저장된 게 없으면 기기 식별자로 조용히 재발급받는다(실패해도 아무것도 지우지 않는다). */
        try {
            val ap = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            if (com.callradar.app.Auth.tok.isNullOrBlank()) com.callradar.app.Auth.load(ap)
            if (com.callradar.app.Auth.tok.isNullOrBlank()) Thread {
                val ok = com.callradar.app.Auth.reissue(this, ap)
                sendDebugLog("TOKEN_HEAL", if (ok) "서비스 시작 시 토큰 재발급 성공" else "재발급 실패(무토큰 유지)")
            }.start()
        } catch (e: Exception) {}
        try { com.callradar.app.DailyNudge.arm(this) } catch (e: Exception) {}   // 아침 알림(빈 금액·주간 성적)
        /* [2026-12-08] 재부팅하면 자동퇴근 알람도 사라진다 → 근무가 끝없이 '근무 중'으로 남고, 그게 플로팅을 띄웠다.
         *  접근성이 다시 붙을 때 다시 건다. 이미 지난 시각이면 OS 가 바로 울려 그 자리에서 퇴근 처리된다. */
        try {
            val wp = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val ws = wp.getLong("work_start", 0L)
            if (ws > 0L) com.callradar.app.WorkAutoEnd.schedule(this, ws, wp.getInt("work_max_hours", 0), wp.getLong("work_paused_total", 0L))
        } catch (e: Exception) {}
        Log.d(TAG, "NaviIntentReceiver v3.1x2 연결됨 (택시앱 전용) | 앱 $appVer")
        Thread {
            Thread.sleep(5000)
            LocalTripDatabase.getInstance(this).syncPendingTrips(this)
        }.start()
        try {
            // [관리자 게이트] 관리자 해금 기기에서만 위치서비스 시작(비관리자는 자동기록 대기, GPS도 안 켬)
            // [재부팅 유령실행 수정 #103] 접근성은 재부팅 시 OS가 자동 재연결됨 → 여기서 무조건 GPS·배지를 켜면
            //  콜도 안 잡았는데 앱이 '자동 실행'된 것처럼 보임(배터리·오해 유발). 근무 중(work_start>0)일 때만
            //  즉시 복구(OS가 접근성을 죽였다 살린 경우)하고, 그 외(재부팅 등)엔 첫 택시앱 이벤트에서 lazy 시작.
            val working = getSharedPreferences("callradar_prefs", MODE_PRIVATE).getLong("work_start", 0L) > 0L
            if (isAdmin() && autoOn() && working) {
                startForegroundService(Intent(this, LocationTrackingService::class.java)); locStarted = true
                /* [2026-12-01] 여기는 **근무 중(working)** 일 때만 도는 자리다. 그래도 raw startService 는
                 *  쓰지 않는다 — 그러면 '플로팅 사용' 설정을 꺼둔 기사에게도 배지가 뜬다.
                 *  11/29 에 showIfWanted 를 만들어 놓고 이 호출만 옛날 것으로 남아 있었다. */
                /* ★ [2026-12-08 대표] "재부팅하고 플로팅이 자동 실행되는 것도 고쳐."
                 *  근무를 안 끈 채 재부팅하면 OS 가 접근성을 다시 붙이는 순간 '근무 중'이라 여기서 띄웠다.
                 *  기사는 아무것도 안 했는데 화면에 버튼이 뜬다 → 부팅 직후 10분은 띄우지 않는다.
                 *  위치·근무 상태는 그대로 두고, 앱을 열거나 콜이 잡히면 그때 뜬다(MainActivity·운행 시작 경로). */
                if (android.os.SystemClock.elapsedRealtime() > 10 * 60_000L) {
                    try { com.callradar.app.FloatingTripService.showIfWanted(this, "접근성 재연결·근무중") } catch (e: Exception) {}
                } else sendDebugLog("FLOAT_SKIP_BOOT", "부팅 ${android.os.SystemClock.elapsedRealtime() / 1000}초 후 재연결 — 플로팅 안 띄움")
                // [v50 배지 자가복구] OS가 접근성을 죽였다 살린 경우, 진행 중이던 운행 화면을 즉시 재스캔해
                //   트립을 이어받아 배지를 다시 켠다(놓쳐서 카드알림으로만 잡히던 것 방지). 활성 콜 화면일 때만 동작.
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        val root = rootInActiveWindow
                        val pkg = root?.packageName?.toString()
                        if (pkg != null && TAXI_APPS.contains(pkg) && activeTripId <= 0) {
                            lastTaxiPlatform = PLATFORM_NAMES[pkg] ?: "카카오T"; lastPlatform = lastTaxiPlatform
                            sendDebugLog("SERVICE", "재연결 복구 스캔 | $pkg")
                            extractTaxiInfo(pkg)
                        }
                    } catch (e: Exception) {}
                }, 2000)
            }
            // [v93] 로그에 '왜' 안 켰는지 정확히 남긴다.
            //  예전 문구는 조건이 셋인데 둘만 말해서(관리자·토글), 실제로는 '미출근'이라 안 켠 건데도
            //  "관리자 미해금 또는 OFF"로 찍혔다. 자동출근이 왜 안 되는지 추적하느라 헛돌았다.
            else Log.d(TAG, "위치서비스 미시작 — admin=${isAdmin()} auto=${autoOn()} working=$working (셋 다 참이어야 즉시 시작. 아니면 첫 택시앱 이벤트에서 lazy 시작)")
        } catch (e: Exception) {
            Log.e(TAG, "GPS 시작 실패: ${e.message}")
        }
    }

    // [관리자 게이트] 자동기록은 관리자 해금(is_admin) 기기에서만. 오픈 배포지만 일반 유저는 접근성 켜도 무동작.
    // [v44 Fix C] 관리자(is_admin)뿐 아니라 부여받은 권한(acct_entitled)도 자동기록 허용 — 테스트 기사 권한자 반영.
    private fun isAdmin(): Boolean = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).let { it.getBoolean("is_admin", false) || it.getBoolean("acct_entitled", false) || it.getBoolean("auto_free_open", false) }
    // [자동기록 시작/종료] 앱 인앱 토글. 접근성은 켜둔 채 이 값으로 실제 기록 on/off (앱이 접근성 자체를 못 끔).
    // [근본해결] free_open(전원 개방) 켜지면 별도 토글 없이도 자동기록 ON — "접근성만 켜고 토글 안 켜서 안 되는" 함정 제거.
    // [v56] 자동기록 on/off는 토글(auto_record_on)이 유일 기준. 유저가 토글을 만진 적 있으면(auto_record_touched) auto_free_open이 켜져 있어도 OFF면 진짜 OFF.
    //  아직 안 만진 유저는 기존대로 자격(auto_free_open)으로 기본 동작 → 회귀 방지.
    private fun autoOn(): Boolean = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).let {
        if (it.getBoolean("auto_record_touched", false)) it.getBoolean("auto_record_on", false)
        else it.getBoolean("auto_record_on", false) || it.getBoolean("auto_free_open", false)
    }
    @Volatile private var locStarted = false   // [관리자 게이트] GPS 서비스 지연 시작 여부

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        touchAlive()   // ★ 게이트보다 **먼저**. 게이트에 막혀도 '서비스는 살아 있었다'는 사실은 남아야 한다.
        if (!isAdmin() || !autoOn()) return   // [게이트] 관리자 아니거나 자동기록 OFF면: 자동 파싱·트립생성 전부 스킵
        val pkg = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != "com.android.systemui") { UberReserveAlarm.fgPkg = pkg; UberReserveAlarm.fgAt = System.currentTimeMillis() }
        if (pkg !in TAXI_APPS) return
        // [관리자 게이트] 접근성 켠 뒤에 관리자 해금한 경우 + [#103] 재부팅 대기 상태에서 첫 택시앱 이벤트 → 여기서 1회 지연 시작.
        if (!locStarted) { try {
            startForegroundService(Intent(this, LocationTrackingService::class.java)); locStarted = true
            /* ★★ [2026-12-01] **재부팅하면 플로팅이 저절로 뜨던 자리가 여기다.**
             *
             *  재부팅하면 OS 가 접근성을 알아서 다시 붙인다. 그 뒤 기사가 우버·카카오를 한 번
             *  열기만 하면 이 자리가 돌면서 배지를 띄웠다 — 출근도 안 했고 콜도 안 잡았는데.
             *  11/29 에 "일할 때만 띄운다"로 고치면서 출근·운행 두 자리는 showIfWanted 로 바꿨는데,
             *  이 lazy 시작만 옛날 raw startService 그대로였다. 그래서 증상이 남았다.
             *
             *  GPS 는 그대로 켠다(자동기록은 출근 전에도 콜을 잡아야 한다). 배지만 띄우지 않는다.
             *  배지가 필요한 순간은 둘뿐이고 둘 다 이미 제자리에서 부른다:
             *    ① 출근 버튼        → HomeScreen / 간편홈
             *    ② 운행 시작        → 트립 생성 지점(아래 showIfWanted)
             *  근무 중이면 이 자리에서도 띄운다 — 퇴근 전에 접근성이 죽었다 살아난 경우다. */
            val working = getSharedPreferences("callradar_prefs", MODE_PRIVATE).getLong("work_start", 0L) > 0L
            if (working && android.os.SystemClock.elapsedRealtime() > 10 * 60_000L) { try { com.callradar.app.FloatingTripService.showIfWanted(this, "택시앱 첫 이벤트·근무중") } catch (e: Exception) {} }   // [2026-12-08] 부팅 직후엔 안 띄운다
        } catch (e: Exception) {} }
        val now = System.currentTimeMillis()

        // [v3.1x2] 타임아웃 90분 → 6시간 안전상한
        // 원인: 강남→인천공항/지방 장거리는 정체 시 2시간 넘고, 기사가 우버→네이버네비→우버로
        //       화면 전환하면 그 사이 우버 화면이 안 떠서 이벤트 공백이 길어진다.
        //       90분 타임아웃이 진행 중인 #884를 죽이자, 우버 복귀 화면이 lastTripId<=0 이 되어
        //       새 콜(유령 #886 운서동→운서동)로 오인됐다.
        // 해결: 상한을 6시간으로. 그 안이면 운행 중으로 보고 트립 유지 → 복귀해도 유령 안 생김.
        //       마감 시엔 캐시된 요금(lastDetectedFare)을 살린다(0원 마감 방지).
        if (lastTripId > 0 && tripStartedAt > 0 && now - tripStartedAt > MAX_TRIP_DURATION) {
            Log.d(TAG, "트립 6시간 초과, 강제 마감 처리")
            finalizeCurrentTrip(if (lastDetectedFare > 0) lastDetectedFare else 0)
        }

        // [유저제보 103] "운행 중에 우버나 티머니 들어가면 자동기록이 끊긴다"
        //  원인: 여기서 화면에 뜬 앱으로 lastPlatform 을 **매 이벤트 덮어썼다.**
        //  기사는 카카오T·우버·티머니를 동시에 켜두고 먼저 잡히는 콜을 받는다.
        //  카카오 운행 중에 티머니를 열어보면 lastPlatform 이 '티머니고'로 바뀌고,
        //  그 뒤 티머니의 '콜 리스트'(=대기화면)가 진행 중인 **카카오 트립을 취소**시켰다.
        //  우버 홈('온라인 상태입니다')은 카카오 트립을 **완료로 마감**시켰다.
        //  → 운행 중에는 트립의 플랫폼을 고정한다. 화면에 뜬 앱은 lastTaxiPlatform 에만 둔다.
        lastTaxiPlatform = PLATFORM_NAMES[pkg] ?: "카카오T"
        if (lastTripId <= 0 || tripPlatform.isEmpty()) lastPlatform = lastTaxiPlatform

        /* [v3.2.7] 우버 요금 입력칸 타이핑 — 쿨다운을 거치지 않고 바로 받는다.
         *  이 이벤트는 기사가 숫자를 칠 때만 오므로 평소엔 비용이 0이다.
         *  값은 단조증가(1→13→130→1,300→13,000)하므로 마지막 값이 최종 요금이다.
         *  3,000 미만은 치는 중간값이라 버린다(전국 기본요금이 3,800~4,800). */
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            // 이어타기 새 운행을 만드는 중(lastTripId<=0)에 계속 쳐지는 금액 — 마지막 값을 잡아 둔다.
            if (pkg == UBER && lastTripId <= 0 && carryPendingFare > 0) {
                val typedC = (event.text?.joinToString(" ") ?: "")
                val vc = Regex("([0-9][0-9,]{2,})").find(typedC.replace("₩", ""))
                    ?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: 0
                if (vc in 3000..500000) carryPendingFare = vc
            }
            if (pkg == UBER && lastTripId > 0) {
                val typed = (event.text?.joinToString(" ") ?: "")
                val v = Regex("([0-9][0-9,]{2,})").find(typed.replace("₩", ""))
                    ?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: 0
                if (v in 3000..500000) {
                    /* ★★ [2026-11-22] 우버 **이어타기**(연속배차) — 앞 손님 요금이 덮어써지던 것.
                     *
                     *  대표 지적: "이어 타기를 했는데 그게 누락된 거 아닐까? 우버는 계속 이어 타는 게 되니까."
                     *  실측 11/22 로그가 그대로 보여준다:
                     *    18:57:38  TRIP_START  #76349 우버
                     *    19:08:57  UBER_TYPED  #76349 | 8400원   ← 첫 손님. 정확히 읽었다
                     *    (종료 신호 없음 — 다음 콜이 바로 붙어 END_SCREEN 이 안 뜬다)
                     *    19:25     저장         #76349 = 8900원   ← 두 번째 손님 요금으로 덮임
                     *  전표에는 19:09 8,400원과 19:25 8,900원이 **두 건**으로 찍혀 있었다.
                     *  8,400원이 통째로 사라진 것이다.
                     *
                     *  왜 기존 장치가 못 잡았나: R1 이어타기 회복은 '손님 탑승' **버튼 클릭**으로만 돈다.
                     *  카카오T·티머니고는 기사가 누르지만 **우버는 누를 버튼이 없다**(자동으로 넘어간다).
                     *  그래서 우버만 이 구멍에 빠진다. 하루 BOARDING 로그가 3건뿐인 이유다.
                     *
                     *  단서는 타이핑 자체다. **우버에서 요금을 친다 = 그 손님이 내렸다.**
                     *  그러니 열린 운행에서 요금 입력이 또 오면 앞 운행은 이미 끝난 것이다.
                     *  앞에 친 금액으로 마감하면, 새 운행은 기존 경로(lastTripId<=0)가 알아서 연다.
                     *
                     *  간격·다른 금액 조건: 오타를 고쳐 치는 건 몇 초 안에 같은 자리에서 일어난다.
                     *  그건 한 손님이므로 쪼개면 안 된다. 11/17 FARE_TYPING_CUT 사고가
                     *  '시간만 보고 정상 입력을 지운' 것이었다 — 여기선 시간에 **금액 변화**를 겹쳐 둔다.
                     *
                     *  ★ [2026-11-23] 3분 → 60초. 대표 설명:
                     *   "우버는 종료 전에 콜을 주거든. 또 그걸 눌러놓고 있다가 그 사람을 태우러 가니까
                     *    그 사이가 시간이 그 정도 소요될 때도 있고 **바로 탈 때도 있어**."
                     *   바로 타고 짧게 가면 두 번째 입력이 3분 안에 온다. 그러면 못 잡고 또 뭉친다.
                     *   우버 요금칸은 글자마다 신호가 와서 15,288 을 치면 1528 → 15288 이 1초 안에 찍힌다.
                     *   60초면 오타 수정은 절대 안 걸리고, 이어타기는 손님을 태우고 내리는 시간이 있어 넘는다. */
                    val tNow = System.currentTimeMillis()
                    if (uberTypedTrip == lastTripId && uberTypedAt > 0L && uberTypedFare in 3000..500000 &&
                        v != uberTypedFare && tNow - uberTypedAt >= 60_000L) {
                        val prev = uberTypedFare
                        val prevTypedAt = uberTypedAt
                        sendDebugLog("UBER_CARRY", "#$lastTripId | 앞손님 ${prev}원 마감 → 새손님 ${v}원 입력(${(tNow - uberTypedAt)/60000}분 뒤)")
                        uberTypedAt = 0L; uberTypedTrip = -1; uberTypedFare = 0
                        lastDetectedFare = prev
                        try { finalizeCurrentTrip(prev) } catch (e: Exception) { Log.e(TAG, "이어타기 마감 실패", e) }

                        /* ★★ [2026-11-30] 여기서 새 트립을 **만들지 않는다.**
                         *
                         *  한 번 만들게 했다가 로그를 보고 되돌렸다. 기존 경로는 멀쩡했다:
                         *    11-28 12:19:39  UBER_CARRY (앞손님 5200 마감 → 새손님 9289)
                         *    11-28 12:19:41  TRIP_START 우버        ← 2초 뒤 스스로 생겼다
                         *    11-28 12:28:12  TRIP_END #81366 6900원
                         *
                         *  여기서 또 만들면 그 2초 사이에 트립이 하나 더 생겨 **중복**이 된다.
                         *  게다가 그때 보이는 금액(9,289)은 타이핑 중간값이라 금액도 틀린다.
                         *
                         *  11/30 에 6,300원이 사라진 건 이 경로 탓이 아니었다 — 그 손님을
                         *  내려준 뒤 기사가 쉬어서(13:51 → 21:12 공백) 새 콜 화면이 안 왔을 뿐이다.
                         *  그 빈자리는 전표로 메우는 게 맞다(실제로 그렇게 메웠다).
                         *
                         *  대표 지시: "이전 빌드에서 잘 되던 걸 확인하고 교차 검증해."
                         *  확인했고, 잘 되던 쪽을 그대로 둔다. */
                        /* ★★ [2026-12-03] 위 판단은 **새 손님이 아직 타고 있을 때만** 맞았다.
                         *  7일 감사: UBER_CARRY 13건 중 새 운행이 생긴 건 0건. 기사 6명에게서
                         *  9,800·12,500·11,000·14,100·8,700·13,900·7,300·15,700·12,500·7,100원과
                         *  대표 31,100원이 통째로 빠졌다(전표에는 있다).
                         *  여기서 요금을 친다 = 새 손님도 **이미 내렸다**. 진행 중 화면이 다시 뜨지 않으니
                         *  '기존 경로'(lastTripId<=0 에서 생성)는 돌 기회가 없다.
                         *  → 그 자리에서 새 운행을 만든다. lastTripId 가 새 운행을 가리키므로 기존 경로는
                         *    돌지 않아 **중복이 생기지 않는다.** 금액은 이후 타이핑·종료화면이 최종값으로 고친다.
                         *  탑승 시각은 앞 손님 요금을 친 시각으로 추정한다(그때 앞 손님이 내렸다). */
                        carryPendingFare = v
                        carryStartAt = prevTypedAt
                        val cla = LocationTrackingService.currentLat; val clo = LocationTrackingService.currentLng
                        if (cla != 0.0 || clo != 0.0) {
                            sendDebugLog("UBER_CARRY_NEW", "새손님 운행 생성 시도 (${v}원, 탑승추정 ${(tNow - prevTypedAt) / 60000}분 전)")
                            Thread {
                                try { Thread.sleep(800); lastPlatform = "우버"; tripPlatform = "우버"; createNewTripWithGps(cla, clo) }
                                catch (e: Exception) { carryPendingFare = 0; carryStartAt = 0L }
                            }.start()
                        } else {
                            carryPendingFare = 0; carryStartAt = 0L
                            sendDebugLog("UBER_CARRY_WAIT", "GPS 없음 — 새손님 ${v}원 운행을 못 만듦")
                        }
                    }
                    /* ★★ [2026-11-27] **타이핑이 올 때 그 화면을 같이 읽는다.**
                     *
                     *  대표 확인: "우버 종료 화면에는 61,000원과 통행료 3,200원이 표기가 되어 있잖아."
                     *  맞다. 그런데 오늘 공항 운행(#79876)에서 앱은 61,000만 잡고 통행료를 놓쳤다.
                     *
                     *  로그가 이유를 보여준다 — 05:28 에 UBER_TYPED 가 두 번(6,100 → 61,000) 찍히고
                     *  바로 END_SCREEN(홈)이 왔다. **UBER_FINAL 이 한 번도 없다.**
                     *  즉 요금 화면의 '전체 텍스트'를 읽는 경로가 아예 안 돌았다.
                     *  타이핑 이벤트(TEXT_CHANGED)는 **그 글자만** 주고 화면을 안 준다.
                     *  입력하고 확인을 바로 누르면 화면 스캔이 끼어들 틈이 없다.
                     *
                     *  그래서 타이핑이 온 **그 자리에서** 창을 읽는다. 통행료가 거기 떠 있으니까.
                     *  글자마다 오는 이벤트라 2초에 한 번으로 제한한다 — 매 글자 스캔은 배터리를 먹는다. */
                    if (tNow - lastTypedScanAt > 2000L) {
                        lastTypedScanAt = tNow
                        try {
                            val sl = ArrayList<String>()
                            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?) {
                                n ?: return
                                n.text?.toString()?.trim()?.let { if (it.isNotEmpty()) sl.add(it) }
                                n.contentDescription?.toString()?.trim()?.let { if (it.isNotEmpty()) sl.add(it) }
                                for (i in 0 until n.childCount) walk(n.getChild(i))
                            }
                            collectRoots(pkg).forEach { walk(it) }
                            val st = sl.joinToString("\n")
                            val tv = extractToll(st)
                            if (tv > 0 && tv != pendingToll) {
                                pendingToll = tv
                                sendDebugLog("TOLL_TYPED", "#$lastTripId | 입력 중 화면에서 통행료 ${tv}원")
                            }
                        } catch (e: Exception) {}
                    }
                    uberTypedAt = tNow; uberTypedTrip = lastTripId; uberTypedFare = v
                    lastDetectedFare = v
                    /* [2026-11-17] 여기 있던 "타이핑 직후 마감이면 치다 만 숫자" 검사는 뺐다.
                     *  우버는 금액을 다 치고 확인을 누르면 마지막 타이핑과 마감 사이가 2~3초다.
                     *  정상 입력이 전부 그 검사에 걸려 11/17 두 건(60,100·61,200원)이 0원이 됐다.
                     *  치다 만 숫자는 거리로 잡는다 — finalizeCurrentTrip 의 FARE_SUSPECT_ZERO. */
                    try { sendDebugLog("UBER_TYPED", "#$lastTripId | ${v}원 | ${typed.take(40)}") } catch (e: Exception) {}
                    /* [2026-11-23] 여기에 화면 트리를 통째로 찍는 진단을 잠깐 넣었다가 뺐다.
                     *  우버 요금 화면에는 **손님 이름**이 떠 있다(영상 실측: 금액칸 위에 그대로 보인다).
                     *  그걸 긁어 서버로 보내면, 기사 56명분 손님 정보를 모으는 꼴이 된다.
                     *  개인위치정보까지 암호화하는 앱에서 이쪽이 뚫리면 앞뒤가 안 맞는다.
                     *  우버 화면은 기사마다 같으므로 **대표 폰 한 대**로 확인하고 지운다. */
                }
            }
        }

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val clickedText = event.contentDescription?.toString()
                ?: event.text?.firstOrNull()?.toString() ?: ""
            if (pkg == UBER && clickedText.trim().startsWith("콜 수락")) try { trOnTap() } catch (e: Exception) {}   // [대표 전용] 운행리스트 반응시간
            Log.d(TAG, "클릭 감지: $clickedText")
            // [v3.1t] 우버 완료 버튼 클릭 → 즉시 금액 읽기
            // 구버전: "일반 콜 운행완료" / 신버전: "일반 콜 완료"(수금화면) 둘 다 감지
            if (clickedText.contains("운행 완료") || clickedText.contains("운행완료") ||
                (clickedText.contains("콜") && clickedText.contains("완료"))) {
                Log.d(TAG, "우버 완료 클릭! 즉시 금액 읽기")
                //  [103] 다른 앱에서 누른 '완료'는 내 트립의 완료가 아니다.
                if (lastTripId > 0 && screenOwnsTrip(pkg)) {
                    try {
                        // [2026-11-24] 여기도 창 하나만 봤다. 완료 직후엔 결제 팝업·키보드가 활성 창을 가져간다.
                        val clickRoots = collectRoots(pkg)
                        if (clickRoots.isNotEmpty()) {
                            val fareLines = mutableListOf<String>()
                            fun t(n: android.view.accessibility.AccessibilityNodeInfo?) { n ?: return; n.text?.toString()?.trim()?.let { if (it.isNotEmpty()) fareLines.add(it) }; for (i in 0 until n.childCount) t(n.getChild(i)) }
                            clickRoots.forEach { t(it) }
                            // [v99 #12559] 이 경로는 pkg 를 안 넘겨서 우버 하한이 안 걸리고 있었다(수정 반쪽).
                            //  pkg 를 넘기면 isUberFareScreen 허용목록까지 같이 켜져 기존 동작이 바뀌므로,
                            //  하한만 호출부에서 적용한다.
                            val fare = if (pkg == UBER) uberFloor(extractFare(fareLines)) else extractFare(fareLines)
                            sendDebugLog("CLICK_END", "$lastPlatform | $clickedText | ${fare}원")
                            finalizeCurrentTrip(fare)
                        }
                    } catch (e: Exception) { Log.e(TAG, "완료 금액 읽기 실패: ${e.message}") }
                }
                return
            }
            // ── [유저제보] 티머니 콜 취소를 못 잡는다 ────────────────────────────
            //  티머니고의 취소는 '콜 취소' → **'승객 신고 사유' 창**(승객 없음/승객 취소/…) → [신고] 다.
            //  지금까지는 '콜 리스트'(대기화면)로 돌아오는 것만 보고 있었는데,
            //  이 신고 창을 거치는 동안 화면 텍스트가 달라서 취소를 놓쳤다.
            //  창이 뜬 것만으로는 취소가 아니다(기사가 [취소]로 닫을 수 있다).
            //  **[신고] 버튼 클릭**이라는 확실한 신호에서만 트립을 지운다.
            if (clickedText.trim() == "신고" && cancelDialogSeenAt > 0 &&
                now - cancelDialogSeenAt < 120000L && lastTripId > 0 && screenOwnsTrip(pkg)) {
                Log.d(TAG, "🚫 티머니 승객신고(콜취소) 확정 → 트립 취소")
                sendDebugLog("CANCEL_REPORT", "#$lastTripId | $lastPlatform | 승객 신고로 콜 취소")
                cancelDialogSeenAt = 0L
                deleteCurrentTrip()
                return
            }
            // [취소후 새콜] '이 손님 다시 만나지 않기'(승객 차단)는 '손님'이 들어가지만 탑승/길안내가 아님 → 제외.
            //   이걸 클릭으로 오인하면 감지 억제창이 걸려 취소 직후 새 콜을 못 잡는다.
            if ((clickedText.contains("길안내") || clickedText.contains("탑승") || clickedText.contains("손님"))
                && !clickedText.contains("만나지") && !clickedText.contains("다시 만나") && !clickedText.contains("차단")) {
                Log.d(TAG, "길안내/탑승/손님 버튼 클릭! 즉시 파싱")
                if (!clickedText.contains("길안내")) sendDebugLog("CLICK", "$lastPlatform | $clickedText")  // [perf] 길안내 연타는 로그 안 함(과다 네트워크 제거), 탑승/손님만
                // 손님 탑승 클릭 시 → 이 운행은 실제 운행 (장거리/정체여도 취소 방지)
                // [정확도] 실제 '탑승' 클릭 순간 = 진짜 픽업 지점. 출발지를 여기로 다시 찍어 콜수락~픽업 빈이동을 출발지에서 제외.
                if (clickedText.contains("탑승")) {
                    // [R1 유령트립 자동회복] 이전 트립이 이미 탑승완료로 열려있는데(종료 놓침) 또 '손님 탑승'이 눌리면
                    //   = 새 손님/새 콜. 유령 트립을 캐시요금으로 마감하고 새 트립이 생기게 한다(그냥 두면 새 콜이 유령에 합쳐짐).
                    //   시간이 아니라 '새 탑승'이라는 양성 신호로만 동작 → 장거리(공항) 운행 오인 종료 없음.
                    //   30초 가드: 접근성이 같은 클릭을 중복 발생시켜 방금 시작한 트립을 마감하는 것 방지.
                    if (lastTripId > 0 && passengerBoarded && System.currentTimeMillis() - tripStartedAt > 30000L) {
                        Log.d(TAG, "🔁 새 손님 탑승인데 이전 트립 #$lastTripId 미마감 → 다음 스캔에 유령 마감+새 트립")
                        sendDebugLog("STALL_RECOVER", "#$lastTripId | 새 탑승 감지 → 유령 마감 예약")
                        forceNewTripOnNextScan = true
                        carryBoardToNextTrip = true
                    }
                    passengerBoarded = true; autoBoarded = true; Log.d(TAG, "✅ 손님 탑승(클릭) → 취소방지 활성 + 출발지 재설정")
                    restampOriginAtBoarding()
                    saveTripState()   // [103-2] 탑승상태·재설정 출발지를 디스크에
                }
                clickHandledUntil = now + CLICK_SUPPRESS_WINDOW
                lastTriggerTime = now
                Handler(mainLooper).postDelayed({ extractTaxiInfo(pkg) }, 300)
                return
            }
        }

        if (now < clickHandledUntil) return
        if (now - lastTriggerTime < TRIGGER_COOLDOWN) return
        lastTriggerTime = now
        Handler(mainLooper).postDelayed({ extractTaxiInfo(pkg) }, 500)
    }

    /**
     * [유저제보 103] 이 화면(pkg)이 **지금 진행 중인 트립의 앱**인가?
     *
     * 기사는 카카오T·우버·티머니를 동시에 켜두고 먼저 잡히는 콜을 받는다.
     * 그래서 카카오 운행 중에 우버·티머니를 열어보는 건 아주 흔한 일이다.
     * 그런데 남의 앱 대기화면은 진행 중인 내 트립에 대해 **아무 정보도 주지 않는다.**
     *   · 티머니 '콜 리스트'  → 카카오 트립을 취소(삭제)시켰다
     *   · 우버 홈 '온라인 상태입니다' → 카카오 트립을 완료로 마감시켰다
     * 둘 다 "운행 중에 다른 앱 들어가면 자동기록이 끊긴다"로 나타난다.
     *
     * tripPlatform 이 비어 있으면(구버전 상태 복원 등) 판단할 근거가 없으므로 막지 않는다.
     * 막는 쪽으로 기울면 정상 마감까지 놓쳐 유령트립이 되므로, 확실할 때만 막는다.
     */
    /* ★★ [2026-11-24] 화면을 **창 하나가 아니라 전부** 읽는다.
     *
     *  [증상] 우버 '최종 금액' 줄을 한 번도 못 읽었다 — UBER_FINAL 로그 0건.
     *   그래서 통행료가 늘 0으로 들어갔다. 11/24 오전 전표 대조에서 그 증거가 나왔다:
     *   역삼동→금토동(#77399) 미터 16,200원인데 전표는 22,200원. 6,000원이 통행료인데
     *   앱에는 toll=0 이었다. 반나절 전표 75,100원 중 통행료 6,000 + 호출료 7,500 이 비었다.
     *
     *  [원인] rootInActiveWindow 는 **포커스를 가진 창 하나**만 준다.
     *   요금 입력 화면에서 키보드가 올라오면 활성 창이 **키보드로 넘어간다.**
     *   그러면 접근성 이벤트는 우버에서 왔는데 읽히는 건 키보드 자판이라, 스캔이 통째로 헛돈다.
     *   팝업으로 뜨는 배차 콜카드도 같은 이유로 놓친다 — 그것도 별개의 창이다.
     *
     *  [고치는 법] windows 를 돌며 **같은 앱의 창을 전부** 모은다.
     *   매니페스트에 flagRetrieveInteractiveWindows 가 이미 켜져 있었는데 쓰는 곳이 없었다.
     *   활성 창을 맨 앞에 둬서 기존 순서를 유지한다 — extractFare 가 '라벨 다음 줄'을 보므로
     *   순서가 바뀌면 금액 판정이 흔들린다. 창이 하나뿐인 평소에는 동작이 예전과 똑같다.
     */
    /* ★ [2026-12-08 대표 지시] 우버 공항 예약 자동 수락 — **대표 개인 폰 APK 전용** (BuildConfig.OWNER_AUTO_ACCEPT).
     *  실시간 콜은 물리 터치기가 맡고, 예약만 앱이 수락한다.
     *  스토어 빌드에선 상수 false 라 R8 이 본문을 지운다 → 구글 '읽기만' 신고와 무관.
     *  ▸ 조건: user 1 · 메뉴 토글(owner_auto_accept) ON · 우버 예약 목록 · 카드 도착지 인천공항/영종 · 김포 제외
     *  ▸ 하루 3건, 15초 간격. AUTO_ACCEPT 로그. 누른 뒤 8초 동안 다음 화면을 AUTO_ACCEPT_AFTER 로 남긴다.
     *  ▸ 확인창이 뜨면 한 번 더 누른다. */
    @Volatile private var autoAcceptAt = 0L
    @Volatile private var autoAcceptWatchUntil = 0L
    @Volatile private var autoAcceptLastAfter = ""
    private val INCHEON_ORIGIN = Regex("인천|영종|운서동|송도|청라|부평|계양|연수구|남동구|미추홀|검단|인스파이어")
    private val AUTO_AIRPORT = Regex("인천국제공항|인천공항|제1여객터미널|제2여객터미널|영종|운서동|인스파이어|Incheon", RegexOption.IGNORE_CASE)
    private fun nodeText(n: android.view.accessibility.AccessibilityNodeInfo?, sb: StringBuilder, depth: Int = 0) {
        if (n == null || depth > 12) return
        n.text?.toString()?.let { if (it.isNotBlank()) sb.append(it).append(" | ") }
        for (i in 0 until n.childCount) nodeText(n.getChild(i), sb, depth + 1)
    }
    private fun clickUp(n: android.view.accessibility.AccessibilityNodeInfo?): Boolean {
        var c = n; var d = 0
        while (c != null && !c.isClickable && d < 6) { c = c.parent; d++ }
        return c?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    private fun tryOwnerAutoAccept(allText: String) {
        if (!BuildConfig.OWNER_AUTO_ACCEPT) return
        if (!com.callradar.app.UberReserveAlarm.isOwner(this)) return
        val p = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        if (!p.getBoolean("owner_auto_accept", false)) return
        val now = System.currentTimeMillis()
        if (now < autoAcceptWatchUntil) {
            val snap = allText.replace("\n", " / ").take(300)
            if (snap != autoAcceptLastAfter) { autoAcceptLastAfter = snap; sendDebugLog("AUTO_ACCEPT_AFTER", snap) }
            if (allText.contains("예약") && !allText.contains("→")) {
                for (root in collectRoots(UBER)) for (lab in listOf("확인", "수락", "예약 수락")) {
                    root.findAccessibilityNodeInfosByText(lab).firstOrNull { it.text?.toString()?.trim() == lab }?.let {
                        if (clickUp(it)) { sendDebugLog("AUTO_ACCEPT_CONFIRM", lab); autoAcceptWatchUntil = 0L; return }
                    }
                }
            }
            return
        }
        if (now - autoAcceptAt < 15_000L) return
        if (!allText.contains("수락") || !allText.contains("→")) return
        val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.KOREA).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul") }.format(java.util.Date(now))
        val cnt = if (p.getString("auto_accept_day", "") == day) p.getInt("auto_accept_cnt", 0) else 0
        if (cnt >= 3) return
        val c = findAirportCards().firstOrNull() ?: return
        if (clickUp(c.first)) {
            autoAcceptAt = now; autoAcceptWatchUntil = now + 8_000L; autoAcceptLastAfter = ""
            p.edit().putString("auto_accept_day", day).putInt("auto_accept_cnt", cnt + 1).apply()
            sendDebugLog("AUTO_ACCEPT", c.second.replace("\n", " ").take(300))
        }
    }

    /** 우버 예약 목록에서 도착지가 인천공항(김포 제외)인 카드의 [수락 버튼, 카드 글자]. */
    private fun findAirportCards(): List<Pair<android.view.accessibility.AccessibilityNodeInfo, String>> {
        val out = mutableListOf<Pair<android.view.accessibility.AccessibilityNodeInfo, String>>()
        for (root in collectRoots(UBER)) {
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
    private fun checkAirportCard(allText: String) {
        if (System.currentTimeMillis() > com.callradar.app.UberReserveAlarm.airportCheckUntil) return
        if (!com.callradar.app.UberReserveAlarm.isOwner(this)) return
        if (!allText.contains("수락") || !allText.contains("→")) return
        if (BuildConfig.OWNER_AUTO_ACCEPT && getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getBoolean("owner_auto_accept", false)) return
        val c = findAirportCards().firstOrNull() ?: return
        sendDebugLog("AIRPORT_CARD", c.second.replace("\n", " ").take(300))
        com.callradar.app.UberReserveAlarm.airportCardSeen(this, c.second)
    }

    /* ★ [2026-12-09 대표] "녹화 안 해도 콜을 수락한 시간을 체크할 수 있나?"
     *  우버 운행리스트(Trip Radar) 콜카드: 뜬 시각 → '콜 수락' 탭 시각 → '매칭 진행 중' → 결과를 ms 로 남긴다.
     *  결과 문구는 우버 리소스로 확인: driver_offers_job_board_snackbar_invalidation = "모든 요청이 수락되었습니다".
     *  확정됐을 때의 화면 문구는 아직 모른다 → 매칭이 끝난 뒤 3초 동안 안 지면 다음 화면 글자를 TR_RESULT 로 남겨 배운다.
     *  ▸ 대표 폰(user 1)만. 카드엔 손님 출발·도착지가 있어 다른 기사 것은 모으지 않는다(위 호출료 절과 같은 원칙). */
    @Volatile private var trCardAt = 0L
    @Volatile private var trCardKey = ""
    @Volatile private var trCardText = ""
    @Volatile private var trTapAt = 0L
    @Volatile private var trMatchAt = 0L
    @Volatile private var trEndSeenAt = 0L
    @Volatile private var trDone = true
    private fun trFlat(t: String) = t.replace("\n", " / ").take(220)
    private fun trTimes(now: Long) = "반응 ${trTapAt - trCardAt}ms · 매칭표시 ${if (trMatchAt > 0) "${trMatchAt - trTapAt}ms" else "-"} · 결과 ${now - trTapAt}ms"
    private fun trOnScreen(t: String) {
        if (!com.callradar.app.UberReserveAlarm.isOwner(this)) return
        val now = System.currentTimeMillis()
        if (t.contains("콜 수락") && t.contains("운행") && !t.contains("매칭 진행")) {
            val k = t.take(140)
            if (k != trCardKey) {
                trCardKey = k; trCardAt = now; trCardText = t; trTapAt = 0L; trMatchAt = 0L; trEndSeenAt = 0L; trDone = false
                sendDebugLog("TR_CARD", "${trFlat(t)} | gps ${"%.5f".format(LocationTrackingService.currentLat)},${"%.5f".format(LocationTrackingService.currentLng)}")
            }
        }
        // 탭 이벤트를 못 받았어도 '매칭 진행 중'이 보이면 그 순간을 탭으로 본다(반응시간은 몇백 ms 늦게 잡힌다 — 표시해 둔다).
        if (!trDone && trTapAt == 0L && trCardAt > 0L && t.contains("매칭 진행")) {
            trTapAt = now; trMatchAt = now; sendDebugLog("TR_TAP", "반응≤${now - trCardAt}ms (탭 이벤트 없음, 매칭화면 기준)")
        }
        if (trDone || trTapAt == 0L) return
        if (trMatchAt == 0L && t.contains("매칭")) trMatchAt = now
        if (t.contains("모든 요청이 수락되었습니다")) {
            trDone = true; sendDebugLog("TR_LOST", "${trTimes(now)} | ${trFlat(trCardText).take(160)}"); return
        }
        if (now - trTapAt > 60_000L) { trDone = true; return }
        if (!t.contains("매칭") && !t.contains("콜 수락")) {
            if (trEndSeenAt == 0L) trEndSeenAt = now
            else if (now - trEndSeenAt > 3_000L) {
                trDone = true; sendDebugLog("TR_RESULT", "${trTimes(now)} | 다음화면 ${trFlat(t).take(180)} | 카드 ${trFlat(trCardText).take(120)}")
            }
        }
    }
    private fun trOnTap() {
        if (!com.callradar.app.UberReserveAlarm.isOwner(this)) return
        val now = System.currentTimeMillis()
        if (trCardAt == 0L || now - trCardAt > 60_000L || trTapAt > 0L) return
        trTapAt = now
        sendDebugLog("TR_TAP", "반응 ${now - trCardAt}ms | gps ${"%.5f".format(LocationTrackingService.currentLat)},${"%.5f".format(LocationTrackingService.currentLng)}")
    }

    private fun collectRoots(pkg: String?): List<android.view.accessibility.AccessibilityNodeInfo> {
        val out = ArrayList<android.view.accessibility.AccessibilityNodeInfo>(3)
        fun ok(r: android.view.accessibility.AccessibilityNodeInfo?): Boolean =
            r != null && (pkg == null || r.packageName?.toString() == pkg)
        try { rootInActiveWindow?.let { if (ok(it)) out.add(it) } } catch (e: Exception) {}
        try {
            for (w in windows) {
                val r = try { w.root } catch (e: Exception) { null }
                if (!ok(r)) continue
                if (out.none { it == r }) out.add(r!!)
            }
        } catch (e: Exception) {}
        return out
    }

    private fun screenOwnsTrip(pkg: String): Boolean {
        if (lastTripId <= 0 || tripPlatform.isEmpty()) return true
        return (PLATFORM_NAMES[pkg] ?: "") == tripPlatform
    }

    private fun extractTaxiInfo(pkg: String) {
        if (isProcessingTaxiScreen) return
        isProcessingTaxiScreen = true
        try {
            /* [2026-11-24] 활성 창 하나가 아니라 이 앱의 창을 전부 읽는다(위 collectRoots 머리말 참고).
             *  키보드가 포커스를 가져가면 예전엔 여기서 조용히 헛돌았다. */
            val roots = collectRoots(pkg)
            if (roots.isEmpty()) return
            val lines = mutableListOf<String>()
            fun traverse(node: android.view.accessibility.AccessibilityNodeInfo?) {
                node ?: return
                node.text?.toString()?.trim()?.let { if (it.isNotEmpty()) lines.add(it) }
                node.contentDescription?.toString()?.trim()?.let { if (it.isNotEmpty()) lines.add(it) }
                for (i in 0 until node.childCount) traverse(node.getChild(i))
            }
            roots.forEach { traverse(it) }
            // 창이 둘 이상 잡힌 순간이 바로 예전에 놓치던 순간이다. 얼마나 자주인지 보려고 남긴다.
            if (roots.size > 1) sendDebugLog("MULTI_WINDOW", "$pkg | 창 ${roots.size}개 | 줄 ${lines.size}")
            val allText = lines.joinToString("\n")
            if (pkg == UBER) try { trOnScreen(allText) } catch (e: Exception) {}   // [대표 전용] 운행리스트 결과
            com.callradar.app.HomewardAlert.noteScreen(allText)   // [2026-12-03] 귀로 팝업이 결제 화면을 덮지 않게
            Log.d(TAG, "택시앱($lastPlatform) 화면:\n${allText.take(500)}")

            /* ★★ [2026-11-24] 우버 **호출료 콜 감지** — 배차 순간부터 알 수 있다(대표 녹화 2건으로 확인).
             *
             *  배차 화면 배지가 세 가지다:  `✈ 가맹 전용 콜 ✈`  /  `🚨 호출료 콜 🚨`  /  `일반 콜`
             *  운행 완료 버튼에도 같은 배지가 붙는다(`🏆 가맹 전용 콜 🏆 운행 완료` 등).
             *
             *  왜 필요한가 — 호출료는 **요금 입력 화면에 아예 안 나온다.** 우버가 나중에 정산에 얹기 때문이다.
             *  실측(대표 전표 대조, 11/22~23): 하루 33,000원. 매출의 약 6%가 그렇게 비었다.
             *
             *  금액은 그 자리에서 알 수 없으니 **"이 운행엔 호출료가 붙는다"는 사실만** 표시해 두고,
             *  퇴근할 때 비어 있는 것만 모아 기사에게 묻는다.
             *  ※ 금액을 추측하지 않는다. 11/17 에 추측 규칙(FARE_TYPING_CUT)이 139,800원을 지웠다.
             *    그때 배운 것 — **모르면 비워두고 묻는다. 채워 넣지 않는다.**
             *
             *  이모지는 기기·버전마다 달라질 수 있어 글자('호출료 콜')로만 본다. */
            if (pkg == UBER) {
                if (allText.contains("호출료 콜")) {
                    callFeeBadgeAt = System.currentTimeMillis()
                } else if (allText.contains("일반 콜") || allText.contains("가맹 전용 콜")) {
                    // 다른 배지가 보였다 = 이 콜엔 호출료가 없다. 들고 있던 표시를 버린다.
                    callFeeBadgeAt = 0L
                }
                val badgeFresh = callFeeBadgeAt > 0L && System.currentTimeMillis() - callFeeBadgeAt < 10 * 60_000L
                if (badgeFresh && lastTripId > 0 && lastCallFeeFlagTripId != lastTripId
                    && lastPromoTripId != lastTripId && screenOwnsTrip(pkg)) {
                    lastCallFeeFlagTripId = lastTripId
                    callFeeBadgeAt = 0L
                    sendDebugLog("CALLFEE_BADGE", "#$lastTripId | 호출료 콜 배지 → 입력 대기 표시")
                    putTripPromoPending(lastTripId)
                    notifyCallFeePending()
                }
            }

            // [v53] 화면주소 파싱 제거 — 가맹 화면 라벨('출발/도착')을 POI로 오긁는 회귀(#101).
            //   주소는 전부 GPS 역지오코딩(탑승·완료 순간)만 사용한다. extractScreenAddress는 더 이상 호출하지 않음.

            /* ★★ [2026-11-26] **콜카드(수락 전 호출 알림) 집계.**
             *
             *  대표 제보(11/25 21:54): 이천 부발읍에서 서울 자양3동행 티머니GO 콜이 떴는데
             *  운행 중이라 못 받았다. 그 사실은 지금 어디에도 안 남는다.
             *  레이더는 운행 기록으로 수요를 역산하므로 **잡은 콜만** 본다 —
             *  시외에서 "기다릴까 빈차로 갈까"를 가르는 정보가 통째로 비어 있다.
             *
             *  ★★★ 대표 지시: **"운행으로 잡히면 안 되는 거야."** 세 겹으로 막는다.
             *   ① 여기는 트립을 만드는 코드보다 **위**다. 판정되면 그 자리에서 return —
             *      아래 isActiveCallScreen·createNewTripWithGps 에 **도달하지 않는다.**
             *   ② 판정 조건이 '수락 버튼 + 거절 버튼' 둘 다다. 운행 중 화면엔 '거절'이 없다.
             *   ③ 이 경로는 lastTripId·passengerBoarded 등 트립 상태를 **한 글자도 안 건드린다.**
             *      서버로도 trips 와 무관한 엔드포인트(/api/callcard)로만 나간다.
             *
             *  [보내는 것] 출발 동 · 도착 동 · 플랫폼. 그게 전부다.
             *  건물·문 이름("SK하이닉스 본사 행복3문")은 **보내지 않는다** — 남의 손님 정보다.
             *  화면 원문도, user_id 도 안 보낸다. 서버는 동 단위 카운터만 올린다. */
            run {
                val flat = allText.replace(" ", "")
                if (flat.contains("콜수락") && flat.contains("거절")) {
                    try { collectCallCard(pkg, lines) } catch (e: Exception) {}
                    return   // ← 트립 로직으로 내려가지 않는다
                }
            }

            // [티머니 취소] 승객 신고 사유 창 감지 — 창 자체는 취소가 아니고, [신고] 클릭의 근거로만 쓴다.
            if (allText.contains("승객 신고 사유") || allText.contains("승객 없음") ||
                (allText.contains("부당 요구") && allText.contains("다른 승객 탑승"))) {
                cancelDialogSeenAt = System.currentTimeMillis()
                sendDebugLog("CANCEL_DIALOG", "$lastPlatform | 승객 신고 사유 창 감지")
            }
            if (lastTripId <= 0 && allText.contains("라이더") && allText.contains("평가")) return

            // 운행 중인데 대기 화면 감지 = 취소 완료
            //  [103] 단, **그 트립을 만든 앱의 대기화면일 때만** 취소로 본다.
            //   카카오 운행 중에 티머니 '콜 리스트'를 열어본 것은 카카오 콜 취소가 아니다.
            if (lastTripId > 0 && screenOwnsTrip(pkg)) {
                val isCancelledToIdle = when (pkg) {
                    TMONEYGO, TMONEYGO_NAVI -> allText.contains("콜 리스트") && !allText.contains("출발지 길안내") && !allText.contains("목적지 길안내") && !allText.contains("승객 탑승")
                    KAKAO_TAXI -> allText.contains("콜 대기") || allText.contains("퇴근하기")
                    else -> false
                }
                // [v3.1v] 손님 미탑승 시 즉시취소 감지 (기존 60초 → 5초)
                // 카카오T는 콜 수락 직후 대기화면이 안 뜨므로 오탐 위험 낮음
                // 손님 탑승한 경우는 아래 passengerBoarded 분기에서 보호됨
                val minCancelMs = if (passengerBoarded) 60000L else 5000L
                val elapsedMs = System.currentTimeMillis() - tripStartedAt
                if (isCancelledToIdle && elapsedMs > minCancelMs) {
                    if (passengerBoarded) {
                        // 손님 탑승한 운행은 대기화면 스쳐도 취소 안함 (인천공항/지방/정체 대응)
                        Log.d(TAG, "대기화면 감지했으나 손님 탑승상태 → 취소 무시")
                    } else if (elapsedMs > LATE_CANCEL_MS) {
                        /* ★★ 오래 달린 트립은 **지우지 않는다** (2026-08-31 유저 108 제보)
                         *
                         *  제보: "의정부 카카오 자동결제였는데 콜잡고 운행중 떠 있다 어느순간 사라졌습니다."
                         *  누락이 아니라 **잡혔다가 지워진 것**이었다. 탑승 신호는 '손님 탑승' 클릭이나
                         *  '밀어서 운행종료' 화면글자로만 서는데, 장거리 편도에서 내비만 보고 달리면 둘 다 안 잡힌다.
                         *  그 상태에서 **복귀콜을 찾으려고 카카오를 여는 순간** 대기화면이 보여 운행이 지워졌다.
                         *
                         *  서버 실측(60일 872건)이 문턱을 정해줬다 — 취소의 **90.7%가 10분 안에** 일어난다.
                         *    1분미만 51.6% · 1-3분 18.8% · 3-5분 9.6% · 5-10분 10.7% ┃ 그 뒤 꼬리 9.3%
                         *  그 꼬리 81건이 오탐이었다(최장 **233분**짜리도 있었다. 9명이 당했다).
                         *
                         *  ★ 지우는 건 확실할 때만. 애매하면 남긴다.
                         *    남은 유령은 0원이라 서버가 다음 콜에 auto_closed 로 닫고 통계에서 빠진다(정관).
                         *    반대로 지워버린 74,600원은 되돌릴 방법이 없다. 손해가 한쪽으로 훨씬 크다. */
                        if (cancelSkipTripId != lastTripId) {
                            cancelSkipTripId = lastTripId      // 프레임마다 찍히지 않게 한 번만
                            Log.d(TAG, "대기화면 감지했으나 ${elapsedMs/60000}분 경과 → 취소 아님(운행 유지)")
                            sendDebugLog("CANCEL_SKIP", "#$lastTripId | $lastPlatform | ${elapsedMs/60000}분 경과 → 삭제 안 함")
                        }
                    } else {
                        Log.d(TAG, "⚠️ 운행 중 대기화면 → 취소 감지")
                        sendDebugLog("CANCEL_END", "#$lastTripId | $lastPlatform | 대기화면복귀(미탑승) | ${elapsedMs/1000}초")
                        deleteCurrentTrip()
                        return
                    }
                }
            }

            // [v3.1x2] 우버 "미터 요금만 입력" 화면 - 미터요금 캐싱, 통행료 제외
            // 화면 레이아웃: "미터 요금만 입력" 라벨 + 미터요금, 통행료는 별도(있을 때만 표시)
            //   - 통행료 있는 운행: 미터요금 + 통행료(작음) 둘 다 보임 → 최댓값=미터요금
            //   - 통행료 없는 운행: 미터요금만 → 그대로 잡힘
            //   - 입력 중엔 중간값/통행료가 클 수 있으나, 매 프레임 덮어써서 완료 시 미터요금이 최종 캐시됨
            // 라벨 "다음" 금액들만 봐서 홈화면 누적수입(라벨 없음)은 자동 배제.
            if (pkg == UBER && !allText.contains("수금") && !allText.contains("콜 완료")
                && (allText.contains("미터 요금만 입력") || allText.contains("확인하고 계속하기"))) {
                var meterFare = 0
                /* ★★ [2026-11-26] **'최종 금액' 줄을 미터요금 후보에서 뺀다.**
                 *
                 *  11/26 전표 대조에서 드러났다 — #79138 대치동→고매동(용인):
                 *    미터기 39,600원인데 앱은 **41,800원**으로 기록했다. 2,200원이 더 붙었다.
                 *
                 *  원인은 **어제 내가 고친 것의 뒷면**이다. windows 수정으로 '최종 금액' 줄이
                 *  처음 읽히기 시작했는데(그 전엔 UBER_FINAL 이 0건이었다), 아래 미터요금 고르기가
                 *  라벨 뒤 금액 중 **최댓값**을 쓴다. 최종 금액(미터+통행료)이 미터보다 크니
                 *  그게 미터요금 자리로 들어갔다. 그러면 uberFinal == meterFare 가 되어
                 *  아래 UBER_SPLIT 이 차액 0 으로 보고 통행료를 못 가른다.
                 *
                 *  결과: 총액은 맞지만 **통행료가 매출에 섞여** 경비로 안 잡히고,
                 *  전표(카드 결제 39,600만 찍힘)보다 앱이 커 보인다.
                 *
                 *  고치는 법: '최종 금액' 라벨 **바로 다음 줄**은 미터 후보에서 건너뛴다.
                 *  통행료가 없어 미터=최종인 운행은 그 줄을 빼도 미터 입력칸 값이 남아 그대로 잡힌다. */
                /* ★★ [2026-12-02] **'최종 금액' 라벨을 엉뚱한 줄에서 찾고 있었다.**
                 *  새 화면에는 "1개 항목이 **최종 금액**에 자동으로 추가됩니다" 라는 안내문이
                 *  진짜 라벨보다 **먼저** 나온다. indexOfFirst 가 그 안내문을 집으면
                 *  skipIdx 가 '자세히 보기' 줄을 가리키고, 정작 최종 금액(미터+통행료)은
                 *  안 걸러져 그대로 미터요금 자리로 들어간다 — 11/26 에 고친 것이 도로 풀린다.
                 *  안내문을 빼고 **마지막** 라벨을 쓴다. */
                val finalLabelIdx = lines.indexOfLast {
                    (it.contains("최종 금액") || it.contains("최종금액")) && !it.contains("추가")
                }
                val skipIdx = if (finalLabelIdx >= 0) finalLabelIdx + 1 else -1
                /* ★★ [2026-12-02] **통행료 줄도 미터요금 후보에서 뺀다.**
                 *  11/27 캡처 화면이 그 위험을 그대로 보여준다 — 미터칸이 아직 ₩0 인데
                 *  "통행료 및 기타 부과 비용 / +₩3,200" 이 먼저 떠 있다. 아래 고르기가
                 *  최댓값을 쓰므로, 그 프레임에서는 **통행료 3,200이 미터요금 자리로 들어간다.**
                 *  (하한 3000을 겨우 넘는 금액이라 걸러지지도 않는다.)
                 *  라벨 줄과 그 다음 줄을 건너뛴다 — 통행료는 extractToll 이 따로 가져간다. */
                val tollLabelIdx = lines.indexOfFirst {
                    it.contains("통행료") || it.contains("통행 요금") || it.contains("하이패스")
                }
                val labelIdx = lines.indexOfFirst { it.contains("미터 요금만 입력") }
                if (labelIdx >= 0) {
                    for (j in (labelIdx + 1) until lines.size) {
                        val m = Regex("([0-9,]{2,})").find(lines[j].replace("₩", "").trim())
                        val v = m?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: 0
                        // [v99 #12559] 하한 1000 → 3000. 이 화면은 기사가 **타이핑하는 중**인 입력칸이라
                        //  21,500을 치는 동안 2,150 같은 중간값이 그대로 잡혀 서버에 굳는다.
                        //  실측(유저#833, 47분 서울 운행): FARE_CACHE 2150 하나만 오고 최종 프레임은 아예 안 왔다
                        //  → "매 프레임 덮어쓰니 마지막엔 맞아진다"는 전제가 성립하지 않는다(다이얼로그가 닫히며 이벤트 끊김).
                        //  미터요금은 기본요금(전국 3,800~4,800)보다 낮을 수 없으므로 3000 미만은 중간값으로 본다.
                        //  (v100: 그 복구 경로는 누적값을 긁어 요금을 덮어써서 제거했다 — 유저 592 제보.)
                        if (j == skipIdx) continue   // [2026-11-26] 최종 금액 줄은 미터가 아니다
                        if (tollLabelIdx >= 0 && (j == tollLabelIdx || j == tollLabelIdx + 1)) continue  // [2026-12-02] 통행료 줄
                        if (v in 3000..500000 && v > meterFare) meterFare = v  // 최댓값 = 미터요금(통행료보다 큼)
                    }
                }
                // 라벨 못 찾으면 폴백. 여기도 같은 입력 화면이므로 중간값 하한을 건다.
                if (meterFare == 0) meterFare = uberFloor(extractFare(lines, pkg))
                // [유저592 제보] 우버 현금 운행이 '자동결제'로 기록되던 문제.
                //  실제 화면 구분(스크린샷 확인):
                //   · 자동결제 → 금액칸 아래 "자동 결제" 배지 + "일반 콜 운행완료" 버튼
                //   · 직접결제(현금·카드) → "미터 요금만 입력" 제목 + "확인하고 계속하기" 버튼
                //  '자동 결제' 문구가 없으면 기사가 직접 받는 운행이므로 card로 둔다(현금도 여기 포함).
                run {
                    val flat = allText.replace(" ", "")
                    uberPayType = if (flat.contains("자동결제")) "auto" else "card"
                }
                // [통행료] 우버는 통행료를 '요금 입력' 화면에 띄운다(종료 화면이 아니다).
                //  종료 신호가 올 때는 이미 이 화면을 지나갔으므로, 여기서 봐두지 않으면 놓친다.
                //  통행료 없는 운행이면 "발생하지 않았습니다"라 0이 나오고 캐시는 그대로 0이다.
                /* [진단] 통행 문구가 떠 있는데 금액을 못 집으면 남긴다.
                 *  우버가 통행료 표기를 바꾸면 조용히 0이 되고, 그러면 차액이 전부
                 *  통행료로 몰려 수입이 경비로 뒤집힌다. 바뀐 순간을 알아야 한다. */
                extractToll(allText).let { tv ->
                    if (tv > 0) pendingToll = tv
                    else if (allText.contains("통행") && !TOLL_NONE.containsMatchIn(allText)) {
                        sendDebugLog("TOLL_MISS", "#$lastTripId | 통행 문구 있는데 0원 | " + allText.take(120))
                    }
                }

                /* [우버 최종금액] 화면에 '최종 금액'이 따로 찍히면 그게 손님이 낸 전액이다.
                 *  미터요금과 다를 수 있다 — 통행료와 호출료가 붙기 때문이다. */
                var uberFinal = 0
                run {
                    val fi = allText.indexOf("최종 금액").let { if (it >= 0) it else allText.indexOf("최종금액") }
                    if (fi >= 0) {
                        val tail = allText.substring(fi).take(40)
                        uberFinal = Regex("([0-9][0-9,]{3,})").find(tail)
                            ?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: 0
                    }
                    if (uberFinal > 0 || meterFare > 0) {
                        sendDebugLog("UBER_FINAL",
                            "#$lastTripId | 미터=$meterFare | 최종=$uberFinal | 라벨=${fi >= 0} | " + allText.take(140))
                    }
                }
                /* 최종 금액 − 미터 = **통행료 + 호출료**. 우버는 둘 다 있다(대표 확인).
                 *  그래서 "차액 = 통행료"로 단정하면 호출료콜에서 **수입을 경비로** 잘못 잡는다.
                 *  반대로 전부 호출료로 보면 대납한 통행료가 매출이 된다. 어느 쪽이든 순수익이 틀어진다.
                 *
                 *  가르는 순서:
                 *   ① '통행' 라벨이 붙은 금액이 있으면 그게 통행료다 — 라벨이 추론을 이긴다.
                 *      남는 차액은 호출료.
                 *   ② 라벨이 없고 차액이 3,000·5,000·10,000 이면 호출료콜이다(기사 확인: 세 가지 고정).
                 *   ③ 그 밖이면 통행료로 본다(녹화 실측 6,400 = 경인 통행료).
                 *  ②③ 은 추론이므로 어떻게 갈랐는지 로그로 남긴다.
                 *
                 *  ※ [2026-11-17] 여기에 "차액이 1만원 넘으면 1만원은 우버 예약 보너스" 규칙을
                 *    잠깐 넣었다가 뺐다. 대표 확인 — 예약·가맹콜 보너스는 **이미 최종금액에 합쳐져**
                 *    들어온다. 따로 뗄 게 없는데 떼면 통행료를 수입으로 뒤집는다. */
                if (uberFinal > meterFare && meterFare > 0) {
                    val gap = uberFinal - meterFare
                    var how: String
                    if (pendingToll > 0) {                       // ① 라벨 있음
                        val rest = gap - pendingToll
                        if (rest > 0) pendingPromo = rest
                        how = "라벨통행료=${pendingToll}+호출료=${rest}"
                    } else if (gap == 3000 || gap == 5000 || gap == 10000) {   // ② 호출료콜
                        pendingPromo = gap
                        how = "호출료=$gap"
                    } else {                                     // ③ 통행료
                        pendingToll = gap
                        how = "통행료=$gap"
                    }
                    sendDebugLog("UBER_SPLIT", "#$lastTripId | 미터=$meterFare 최종=$uberFinal 차액=$gap | $how")
                } else if (meterFare > 0) {
                    /* ★★ [2026-11-30 대표 실측] 예약콜 10,000원이 통째로 빠졌다.
                     *  전표 13:36 은 18,500원인데 앱은 8,500원만 기록했다(#82668).
                     *  대표: "오후 1시 20분에 탄 그 우버콜은 예약콜이야. 예약콜은 10,000원이 더 높거든."
                     *
                     *  차액을 가르는 로직은 **이미 있고 10,000원도 알고 있다**(위 ② 호출료콜 분기).
                     *  그런데 UBER_SPLIT 로그가 한 줄도 없다 = `uberFinal > meterFare` 가 거짓이었다.
                     *  즉 최종 금액을 **아예 못 읽었다**. 예약콜은 그 화면이 다를 수 있다.
                     *
                     *  여태 이 경우 로그가 하나도 안 남아서, 전표를 맞춰보기 전까지 아무도 몰랐다.
                     *  못 읽었다는 사실 자체를 남긴다 — 다음 예약콜에서 화면 문구가 드러난다.
                     *  (11/17 의 0원 두 건도 로그가 있어서 하루 만에 잡았다.) */
                    sendDebugLog("UBER_NOFINAL",
                        "#$lastTripId | 미터=$meterFare 최종=$uberFinal | 차액 못 냄" +
                        (if (isScreenProbeAccount()) "\n" + allText.take(200) else ""))
                }
                /* [진단] 우버 미터 입력화면인데 금액이 0. 화면 문구가 바뀌면 여기부터 조용해진다.
                 *  11/17 의 0원 두 건도 이 계열이었다 — 로그가 있어서 원인을 하루 만에 잡았다. */
                if (meterFare == 0) {
                    sendDebugLog("FARE_MISS", "우버 미터화면인데 0원 | " + allText.take(140))
                }
                if (meterFare > 0) {
                    /* ★★ [2026-11-25 전표 대조] **이어타기가 또 뭉쳤다.** 24,800원이 날아갔다.
                     *
                     *  11/25 로그 그대로:
                     *    10:14  UBER_TYPED  #78144 | 16,800원      ← 앞 손님
                     *    10:27  FARE_CACHE  #78144 | 6,400원       ← 새 손님 (타이핑 이벤트 없음)
                     *    저장    #78144 = 6,400원
                     *  전표에는 10:15 21,800원 과 10:27 9,400원 **두 건**이 찍혀 있었다.
                     *
                     *  왜 11/22 에 넣은 UBER_CARRY 가 못 잡았나: 그건 **타이핑 이벤트**(TEXT_CHANGED)
                     *  에만 걸려 있다. 다음 손님 요금이 타이핑으로 안 들어오면 — 자동결제거나
                     *  우버가 채워주면 — 비교할 기회 자체가 안 온다. 실제로 10:27 엔 UBER_TYPED 가 없다.
                     *
                     *  그래서 **미터 화면을 읽는 이 자리에서도** 같은 판정을 한다. 여기는 타이핑과 무관하다.
                     *
                     *  [분리하지 않고 합친다]
                     *  앞 손님을 따로 마감하고 새 트립을 만들면 출발지가 '내린 자리'가 되어 궤적이 틀어지고,
                     *  트립 생성이 비동기라 마감과 겹치는 순간이 생긴다. 그 위험을 지지 않는다.
                     *  대표 기준이 분명하다 — "어차피 매출은 총매출만 딱 맞으면 돼, 전표랑."
                     *  서버 전표 판독도 같은 원칙으로 돌아간다("틀린 분해보다 합계가 낫다").
                     *  그래서 두 손님 요금을 **더해서** 한 건으로 남기고, 합쳤다는 사실을 로그로 남긴다.
                     *  전표를 찍으면 두 줄로 다시 갈린다. */
                    run {
                        val tNow2 = System.currentTimeMillis()
                        if (uberTypedTrip == lastTripId && lastTripId > 0 &&
                            uberTypedAt > 0L && uberTypedFare in 3000..500000 &&
                            meterFare != uberTypedFare && tNow2 - uberTypedAt >= 60_000L) {
                            val merged = uberTypedFare + meterFare
                            sendDebugLog("UBER_CARRY_SUM",
                                "#$lastTripId | 앞손님 ${uberTypedFare} + 새손님 ${meterFare} = ${merged}원 " +
                                "(${(tNow2 - uberTypedAt) / 60000}분 간격 · 타이핑 없이 바뀜)")
                            meterFare = merged
                            uberTypedAt = 0L; uberTypedTrip = -1; uberTypedFare = 0
                        }
                    }
                    lastDetectedFare = meterFare
                    // [우버0원수정] 요금을 '본 순간' 서버 트립에 바로 기록 → 완료 감지가 어긋나도 요금 유실 안 됨.
                    //   (finalize는 fare>0일 때만 덮으므로 이 값이 0으로 지워지지 않는다.)
                    if (lastTripId > 0 && meterFare != lastUberWrittenFare) {
                        lastUberWrittenFare = meterFare
                        updateTripFare(lastTripId, meterFare)
                        /* 미터는 fare, 통행료는 toll. 합이 전표의 최종 금액이 된다.
                         *  마감 경로(finalizeCurrentTrip)에서도 pendingToll 을 쓰지만,
                         *  우버는 완료 감지가 어긋나는 일이 있어 **본 순간** 한 번 더 쓴다. */
                        if (pendingToll > 0 && lastTollTripId != lastTripId) {
                            lastTollTripId = lastTripId
                            putTripToll(lastTripId, pendingToll)
                        }
                        // 호출료는 수입이라 promo 로 간다(매출 = fare + promo). 통행료와 섞지 않는다.
                        if (pendingPromo > 0 && lastPromoTripId != lastTripId) {
                            lastPromoTripId = lastTripId
                            putTripPromo(lastTripId, pendingPromo)
                        }
                    }
                    Log.d(TAG, "💰 우버 미터요금 캐싱: ${meterFare}원")
                    sendDebugLog("FARE_CACHE", "우버 미터요금 | ${meterFare}원 | " + allText.take(100))

                    /* ★★ [v100] 우버 연속배차 — 미터 입력창을 **완료로 본다** (유저 592 제보).
                     *
                     *  대표 설명: 우버는 **도착 전에 다음 콜을 미리 배정**한다. 기사는 미리 받아두고,
                     *  하던 운행을 종료·결제한 뒤, 미리 받은 콜의 손님을 태우러 간다.
                     *  → **미터 입력창은 언제나 직전 운행이 끝난 뒤에만 뜬다.**
                     *
                     *  예전엔 여기서 `return // 아직 완료 아님` 하고 **우버 홈·평가 화면**을 기다렸다.
                     *  그런데 연속배차에선 홈으로 안 돌아가고 바로 다음 콜로 간다 → 트립이 안 닫히고,
                     *  다음 콜의 미터가 같은 트립에 계속 덮어썼다.
                     *
                     *  실측(592, 8/29 UTC): #13604 한 트립에 세 콜이 들어갔다.
                     *    18:23 8,200원 ("다음 콜 수락 완료" 표시) → 18:43 8,400원 → 18:57 8,800원
                     *    DB 최종: 46분 · 8,800원 한 건. **실제 25,400원 중 16,600원이 사라졌다.**
                     *
                     *  카카오는 '손님 탑승' 클릭이 있어 R1(새 탑승 → 이전 트립 마감)이 돌지만
                     *  **우버엔 그 버튼이 없어 R1이 한 번도 안 돈다.** 그래서 우버만 이 증상이 난다.
                     *
                     *  중간값 위험은 이미 두 겹으로 막혀 있다 — 하한 3,000(#12559 대응)과
                     *  300초 수정창(`recentFinalTripId`)이 최종 확인 금액으로 되잡는다. */
                    if (lastTripId > 0 && screenOwnsTrip(pkg)) {
                        sendDebugLog("UBER_METER_END", "#$lastTripId | ${meterFare}원 | 미터입력창=완료(연속배차 대응)")
                        uberMeterScreenUntil = System.currentTimeMillis() + 90_000L   // 아래 참조
                        finalizeCurrentTrip(meterFare)
                    }
                }
                /* 이 창이 2초 안에 여러 번 다시 그려진다(실측: 18:23:02·03·04 세 번).
                 * 첫 이벤트에서 마감하면 나머지가 `lastTripId<=0` 을 보고 **그 자리에서 헛 트립**을 만든다.
                 * 그래서 창이 떠 있는 동안은 새 트립 생성을 막는다(아래 생성 지점에서 확인). */
                uberMeterScreenUntil = System.currentTimeMillis() + 90_000L
                return
            }

            // [#4116 미터기 수정결제] 방금 마감한 트립이 있는데, 최종 확인화면 금액이 다르면 그 값으로 갱신.
            //  예: '손님이 직접결제 하셨나요? 미터기 4,800'으로 마감 → 기사가 '입력하신 요금이 맞습니까? 7,800' 수정결제 → 7,800으로 갱신.
            if (carryZeroTripId > 0) {
                if (System.currentTimeMillis() - carryZeroAt > 600000L || passengerBoarded) {
                    carryZeroTripId = -1   // 10분이 지났거나 새 손님이 탔다 → 더는 직전 운행 화면이 아니다
                } else if (pkg == KAKAO_TAXI && allText.contains("자동결제 완료")) {
                    val cf = extractFare(lines, pkg)
                    if (cf > 0) {
                        val tid = carryZeroTripId; carryZeroTripId = -1
                        sendDebugLog("FARE_FIX_CARRY", "#$tid | ${cf}원 (다음 콜 잡은 뒤 뜬 자동결제 완료)")
                        updateTripFare(tid, cf)
                    }
                }
            }
            if (recentFinalTripId > 0 && System.currentTimeMillis() - recentFinalAt < 300000L) {   // [우버0원] 복구창 300초 — 이 블록은 '수정결제 재확인' 용이다(홈 긁기는 v100에서 제거)
                val hasFinal = allText.contains("입력하신 요금이 맞습니까") || allText.contains("자동결제 완료") || allText.contains("결제요청")
                val finFare = extractFare(lines, pkg)
                if (hasFinal && finFare > 0 && finFare != recentFinalFare) {
                    val tid = recentFinalTripId; recentFinalFare = finFare
                    Log.d(TAG, "💱 수정결제 감지: #$tid 요금 갱신 → ${finFare}원")
                    sendDebugLog("FARE_FIX", "#$tid | ${finFare}원 (수정결제)")
                    updateTripFare(tid, finFare)
                }
                /* [v100 제거] '우버 홈 마지막 운행 ₩X' 복구 경로를 없앴다.
                 *
                 *  유저 592 제보(2026-08-30): **8,700원짜리가 저절로 36,800원으로 바뀌었다.**
                 *  36,800 은 그날 우버 매출 합계였다 — 개별 요금이 아니라 **누적값을 긁은 것**이다.
                 *
                 *  원인: "마지막 운행" 이라는 글자의 **윗줄**(lines[idx-1])을 요금으로 썼다.
                 *  우버 홈에서 그 자리에 누적 수입이 오면 그대로 들어가고, 범위(1000~500000)
                 *  안이라 걸러지지도 않는다. 그리고 **조용히 덮어쓴다.**
                 *
                 *  v99 에서 우버 하한을 3,000 으로 올리며 recentFinalFare == 0 으로 남는 경우가
                 *  늘어 이 경로가 더 자주 돌았다. 원래 있던 버그인데 노출을 키운 게 v99 다.
                 *
                 *  왜 고치지 않고 없애나 — 정관 원칙: **틀린 숫자를 조용히 넣는 것보다 빈 칸이 낫다.**
                 *  기사는 왜 바뀌었는지 모르고, 못 알아채면 매출이 틀어진 채로 남는다.
                 *  0원 트립은 **카드 승인 알림 캡처**가 채운다(실제 결제액이라 화면 파싱보다 정확하다). */
            }

            // 완료/결제 신호
            //  [103] 남의 앱 화면은 내 트립을 마감시킬 수 없다.
            //   특히 우버 홈('온라인 상태입니다' + '마지막 운행')은 우버를 안 쓰는 순간에도 떠서,
            //   진행 중인 카카오·티머니 트립을 60초 뒤 마감해버렸다.
            val isCompletionSignal = if (!screenOwnsTrip(pkg)) false else when (pkg) {
                UBER -> allText.contains("영수증") ||
                    allText.contains("결제 완료") || allText.contains("운행이 완료") ||
                    ((allText.contains("운행 완료") || allText.contains("운행완료")) && extractFare(lines, pkg) > 0) ||
                    ((allText.contains("콜 완료") || allText.contains("수금")) && extractFare(lines, pkg) > 0) ||
                    (allText.contains("라이더") && allText.contains("평가해 주세요")) ||
                    // [우버 스톨 회복] 라이더평가 없이 idle 홈("온라인 상태입니다")으로 복귀 = 운행 끝났는데 종료 놓침.
                    //   활성 트립화면 아니고, 60초+ 지난 트립만 → 짧은 오탐/장거리 오인 방지. 요금은 캐시/이미 기록된 값으로 마감.
                    (allText.contains("온라인 상태입니다") && allText.contains("안전 도구 키트") && (allText.contains("마지막 운행") || allText.contains("수입 동향") || allText.contains("오늘 중"))
                        && !allText.contains("미터 요금만 입력") && !allText.contains("승객 탑승") && !allText.contains("운행 시작") && !allText.contains("요금 입력하기")
                        && System.currentTimeMillis() - tripStartedAt > 60000L)
                TMONEYGO, TMONEYGO_NAVI -> allText.contains("자동결제 완료") ||
                    // [티머니고] 완료화면이 결제방식별로 여러 버전 — 금액 미표시 → 마감만(ended_at). 금액은 카드알림이 채움.
                    //   ①카드결제기 결제 ②도착완료(미터기 지불 후) 두 변주 모두 잡는다.
                    allText.contains("카드결제기에서 요금 결제") ||
                    (allText.contains("도착완료") && allText.contains("미터기 지불")) ||
                    (allText.contains("결제 요금") && extractFare(lines, pkg) > 0)
                else -> allText.contains("자동결제 완료") ||
                    (allText.contains("결제 요금") && extractFare(lines, pkg) > 0) ||
                    allText.contains("입력하신 요금이 맞습니까") ||
                    allText.contains("탑승한 손님은 어떠셨나요") ||
                    // [v3.1x] "손님이 직접결제 하셨나요?" 화면은 기사가 미터기 금액을 넣기 전에도 뜬다.
                    // (미터기 미연동 기사: "미터기 요금 0 / 통행 요금 0 / 요금 입력" 상태로 표시)
                    // 이때 완료로 마감하면 0원 트립이 되고, 이후 금액을 입력해도 반영되지 않는다.
                    // → 실제 요금이 잡혔을 때만 완료로 인정한다.
                    (allText.contains("손님이 직접결제 하셨나요") && extractFare(lines, pkg) > 0) ||
                    /* [대표 제보 2026-11-16] "카카오 직접결제건 종료 안 된다 플로팅"
                     *  위 문구는 **구버전**이다. 녹화·캡처로 확인한 현재 화면은 이렇게 뜬다:
                     *    "현장에서 직접 결제를 진행하셨나요?" / "직접 결제 콜" / "네, 받았어요"
                     *  띄어쓰기가 화면마다 달라서(접근성 텍스트가 노드별로 끊긴다) 공백을 지우고 본다.
                     *  '미터기 요금 확인'은 금액이 잡혔을 때만 완료로 인정한다 — 0원 마감 방지는 위와 같은 이유다. */
                    allText.replace(" ", "").let { ns ->
                        ns.contains("직접결제를진행하셨나요") ||
                        ns.contains("직접결제콜") ||
                        ns.contains("네,받았어요") ||
                        (ns.contains("미터기요금확인") && extractFare(lines, pkg) > 0)
                    }
            }

            /* [진단] 카카오 직접결제 화면이 떴는데 요금이 0이면 남긴다.
             *  이 화면은 기사가 미터기 금액을 넣기 전에도 뜬다 — 그때 마감하면 0원 트립이 된다.
             *  완료로 인정하지 않는 건 위에서 막지만, 얼마나 자주 그러는지는 봐야 한다. */
            if (lastTripId > 0 && pkg != UBER &&
                allText.replace(" ", "").let { it.contains("직접결제") || it.contains("미터기요금") } &&
                extractFare(lines, pkg) <= 0) {
                sendDebugLog("DIRECT_NOFARE", "#$lastTripId | ${lastTaxiPlatform} | " + allText.take(120))
            }
            /* ★★ [2026-11-29] **조회 화면을 종료 화면으로 보지 않는다.**
             *
             *  실측 11/29 15:14 — 대표가 우버 '수입 활동'(지난 운행 내역)을 열었다:
             *    END_SCREEN | 뒤로 / 수입 활동 / 날짜 선택기 / 필터 / 11/23 ~ 11/28 / 간단히 /
             *                ₩13,129 / 일반 콜 · 15분 18초 / ₩13,712 / ...
             *    TRIP_END   | #82027 | 58156원     ← 목록의 금액을 긁어 마감
             *    TRIP_START | #82045              ← 바로 새 운행
             *  운행 하나가 둘로 쪼개졌고, 앞쪽에 **58,156원이라는 없는 금액**이 박혔다
             *  (목록에 깔린 ₩13,129·₩13,712 … 를 합친 값이다).
             *  전표에는 그 운행이 56,500원 한 줄뿐이었다.
             *
             *  내역·명세서·수입 화면에는 금액이 잔뜩 깔려 있어서, 종료로 오인하면
             *  **반드시** 엉뚱한 금액이 들어간다. 그래서 이 화면들은 먼저 걸러낸다.
             *  홈 화면과 헷갈리지 않게 '날짜 선택기'·'필터'·기간 표시처럼
             *  **조회 화면에만 있는 것**으로 가린다(홈에도 '수입 동향'·'운행 명세서'는 있다). */
            val isBrowsingScreen = run {
                val f = allText.replace(" ", "")
                f.contains("날짜선택기") ||
                (f.contains("수입활동") && (f.contains("필터") || f.contains("간단히"))) ||
                Regex("\\d{1,2}/\\d{1,2}~\\d{1,2}/\\d{1,2}").containsMatchIn(f)
            }
            if (isCompletionSignal && isBrowsingScreen) {
                sendDebugLog("END_SKIP_BROWSE", "#$lastTripId | 조회 화면이라 마감하지 않음 | " + allText.take(90))
            }
            if (isCompletionSignal && !isBrowsingScreen) {
                if (lastTripId > 0) {
                    val fare = extractFare(lines, pkg)
                    // [로그정확도] 완료화면(우버 라이더평가 등)엔 금액이 안 떠서 fare=0이 되지만
                    //   실제 저장은 캐시된 요금(lastDetectedFare)으로 마감된다 → 로그도 실제 저장값을 찍는다.
                    val loggedFare = if (fare > 0) fare else lastDetectedFare
                    Log.d(TAG, "✅ 운행 종료 신호 ($lastPlatform), 마감 (요금: ${loggedFare}원)")
                    sendDebugLog("TRIP_END", "#$lastTripId | ${loggedFare}원")
                    sendDebugLog("END_SCREEN", allText.take(300))
                    if (lastTripId > 0 && tollSaidZero(allText, pkg)) tollZeroTripId = lastTripId
                    /* ★★ [2026-11-28] 결제수단을 **화면이 말해준다.**
                     *  대표 지적: "우버 직접결제랑 현금결제는 입력은 하나라 구분이 안 된다."
                     *  맞다. 여태 둘 다 payment_type='auto' 로 들어갔고, 그래서 현금이
                     *  회사 정산 매출(카드분)에 섞여 들어갔다.
                     *
                     *  실측(14일 로그): 두 문구가 **한 번도 같이 나오지 않는다**(겹침 0건).
                     *    · '수금'      → 기사가 직접 받는다  (6건)  "뒤로 / 수금 / 승객 성함: ○○ / ₩6,000"
                     *    · '자동 결제' → 우버가 결제한다    (12건) "미터 요금만 입력 / … / 자동 결제 / …"
                     *
                     *  ★ 다만 '수금'을 현금으로 단정하지 않는다.
                     *    11/28 12:26 '수금 ₩4,900' 은 전표 **신용카드** 섹션에 찍혔다 —
                     *    기사가 미터기 카드로 받은 것이다. '수금'은 "직접 받으세요"일 뿐
                     *    현금인지 카드인지는 말하지 않는다. 그래서 'direct'(직접 수령)로만 표시하고,
                     *    현금/카드 확정은 **전표가 한다**(섹션이 곧 결제수단이다).
                     *    모르는 걸 아는 척하지 않는 게 이 앱의 규칙이다. */
                    run {
                        val flat = allText.replace(" ", "")
                        val pay = when {
                            flat.contains("자동결제") -> "auto"
                            flat.contains("수금")     -> "direct"
                            else -> ""
                        }
                        if (pay.isNotBlank() && lastTripId > 0 && lastPayTripId != lastTripId) {
                            lastPayTripId = lastTripId
                            sendDebugLog("PAY_SEEN", "#$lastTripId | $pay")
                            putTripPayment(lastTripId, pay)
                        }
                    }
                    // 통행료는 기사가 대신 낸 돈이라 매출이 아니다. 운행 기록에 별도로 붙여둔다.
                    //  (매출은 미터요금만. 지출 장부 반영은 서버가 처리한다)
                    //  종료 화면에 없으면 앞선 요금입력 화면에서 봐둔 값을 쓴다.
                    val toll = extractToll(allText).let { if (it > 0) it else pendingToll }
                    if (toll > 0 && lastTripId != lastTollTripId) {
                        lastTollTripId = lastTripId
                        sendDebugLog("TOLL", "#$lastTripId | ${toll}원")
                        putTripToll(lastTripId, toll)
                    }
                    finalizeCurrentTrip(fare)
                }
                return
            }

            // 활성 콜 화면 판단 — v3 원본 그대로 + "손님 탑승" 추가
            val isActiveCallScreen = when (pkg) {
                UBER -> allText.contains("탑승 완료") || allText.contains("승객 탑승") ||
                    allText.contains("운행 시작") || allText.contains("요금 입력하기") ||   // [v53 #124-2] '목적지+도착' 단독조건 제거 — 우버 내비 잔여알림('목적지 도착/안내종료') 유령콜 방지
                    isUberStopTripScreen(allText)   // [2026-12-07] 경유지 콜 — 탑승 뒤 화면이 '경유지' 중심이라 위 문구가 안 떠서 경유지 확인 때까지 기록이 안 됐다
                TMONEYGO, TMONEYGO_NAVI -> (allText.contains("출발지 길안내") || allText.contains("목적지 길안내"))
                    && !allText.contains("밀어서 운행종료")
                    && !allText.contains("공지") && !allText.contains("미션")
                    && !allText.contains("Samsung") && !allText.contains("카카오톡")
                // [v3.1 수정] "손님 탑승"/"손님탑승" 추가
                else -> ((allText.contains("길안내") && allText.contains("탑승"))
                    || allText.contains("손님 탑승") || allText.contains("손님탑승"))
                    && !allText.contains("밀어서 운행종료")
                    && !allText.contains("콜 대기") && !allText.contains("배차")
                    && !allText.contains("콜멈춤") && !allText.contains("수락")   // [#7 오탐] 가맹 콜노출/미수락(콜멈춤·수락 버튼) 화면은 트립 아님
                    && !allText.contains("자동배차") && !allText.contains("목적지 부스터") && !allText.contains("자동노출")   // [#7-2] 가맹 자동배차 콜카드(목적지부스터/자동노출) 오탐 제외
            }

            /* ★★ [2026-11-30] 픽업 구간 처리는 **isActiveCallScreen 가드 앞**에 둔다.
             *
             *  처음에 가드 뒤에 뒀다가 올리기 직전에 잡았다 — 거기서는 한 줄도 안 돈다.
             *  우버의 '활성 콜 화면' 조건은 `탑승 완료 / 승객 탑승 / 운행 시작 / 요금 입력하기` 인데,
             *  픽업 가는 중 화면에는 그 중 **아무것도 없다**. 영상으로 확인한 실제 문구는
             *  "🏆 가맹 전용 콜 🏆 시작" 과 "○○님 픽업" 이다. 그래서 픽업 화면은 통째로
             *  "콜 화면 아님 → 무시" 로 빠진다. 컴파일이 된다고 도는 게 아니다.
             *
             *  여기서 하는 일은 **읽기와 보관뿐**이라 가드 앞에 둬도 안전하다. */
            /* ★★ [2026-11-30] 우버 픽업 구간. 두 가지를 여기서 한다.
             *
             *  ① 픽업까지 거리·시간을 화면에서 읽는다 (우버가 숫자로 띄워준다)
             *  ② 「○○님 픽업」이 **사라지면** 탑승으로 보고 출발지를 픽업지점으로 확정한다
             *
             *  ②가 왜 이 모양인가. 우버는 여태 **출발지가 콜 수락 지점에 그대로 남아 있었다.**
             *  위 블록이 '탑승 완료'를 보면 재설정하게 되어 있지만, 트립을 만들 때
             *  `if (lastPlatform == UBER) passengerBoarded = true` 가 먼저 돌아서
             *  `!passengerBoarded` 조건이 **절대 참이 안 됐다** — 죽은 코드였다.
             *  실측이 뒷받침한다: 14일 BOARDING 로그 8건이 전부 카카오T, 우버는 0건.
             *  그래서 우버 운행의 출발지는 픽업 거리만큼 틀려 있었고, 그 origin 을
             *  귀로·레이더·핫존이 다 쓰고 있었다(플랫폼마다 뜻이 달랐다).
             *
             *  ★ 그래서 **출발지는 건드리지 않기로 했다**(아래 분기 주석 참고).
             *    미리받기에서 앞 운행의 출발지를 도착지로 덮어쓰는 길이 열려 있었다.
             *    여기서 하는 일은 픽업 거리를 읽어 두는 것과 로그를 남기는 것뿐이다.
             *    기존 동작은 한 줄도 바뀌지 않는다 — 순수 추가다. */
            /* ★★ [2026-11-30 대표 정리] "콜 잡고 고객이 탑승할 때, 즉 귀로 지점을 잡기 위해
             *  넣은 것을 **별도로** 잘 작동되게 해야 하는 거야. 우버·카카오·티머니.
             *  지금까진 이 기능이 있다고 생각했는데 없어서 넣은 거잖아."
             *
             *  맞다. 그리고 지금 3사의 사정이 다르다:
             *    카카오T·티머니고 — '손님 탑승' **클릭**을 잡아 출발지를 픽업 지점으로 고친다(작동 중)
             *    우버          — 누를 버튼이 없어 **아무것도 안 한다**. 출발지가 콜 수락 지점에 남는다
             *
             *  우버를 고치려면 '픽업이 끝난 순간'을 알아야 하는데, 그걸 추측으로 정하면
             *  미리받기에서 **앞 운행의 출발지를 도착지로 덮어쓴다**(오늘 그 길을 만들었다가 뺐다).
             *  그래서 이번 빌드에서는 **관측만** 한다 — 화면과 시각과 트립 유무를 기록해서,
             *  '픽업 안내가 트립 생성 전에 뜨는가 후에 뜨는가'를 내일 데이터로 가린다.
             *  대표 설명("우버는 콜 잡으면 녹색, 손님 태우면 빨강")대로라면 트립은 탑승 때 생기고,
             *  그러면 픽업 안내는 트립 **전에** 보여야 한다. 사실이면 지금 코드가 보는 조건
             *  (lastTripId > 0)이 애초에 틀린 것이다 — 그것부터 확인한다.
             *
             *  ★ 여기서는 **아무 동작도 바꾸지 않는다.** 읽고, 기억하고, 로그만 남긴다. */
            /* ★★ [2026-12-01 대표 확인] "오전에 우버 테스트했어. 미션 잡혔나 봐봐."
             *  → 안 잡혔다. 보는 **타이밍**이 틀렸다.
             *
             *  퀘스트 파싱이 '운행 종료 신호' 블록 안에만 있었다. 그런데 오늘 END_SCREEN 로그에는
             *  '운행 리스트 / 수입 동향 / 기본 설정'만 있고 **'퀘스트'라는 글자가 없다.**
             *  퀘스트 카드는 홈이나 픽업 화면에 뜬다 — 실제로 "2 | 3 / 피크 타임 퀘스트"는
             *  픽업 화면에서 보였고, 그것도 내가 어제 넣은 픽업 로그에 **우연히 섞여** 남았다.
             *  (어제 픽업 코드가 isActiveCallScreen 뒤에 있어 한 줄도 안 돌던 것과 같은 실수다.)
             *
             *  그래서 종료 블록에서 꺼내 **우버 화면이면 언제든** 보게 한다.
             *  읽기만 한다 — 아직 기록하지 않는다. 퀘스트마다 조건이 달라서
             *  (주말 15/20/25/30회, 평일 오전 3/4/5회, '서울에서 시작' 같은 단서)
             *  우리가 횟수를 세면 반드시 어긋난다. 우버가 말하는 숫자를 며칠 받아 적고 올린다. */
            /* ★★ [2026-12-01 대표 요청] **우버 수입 화면에서 퀘스트(미션) 보상을 읽는다.**
             *
             *  여태 퀘스트는 **전표를 넣어야만** 들어왔다(과거 3건 40,000원이 전부 그 경로다).
             *  오늘도 우버에선 완료됐는데(1회 ₩1,500 + 3회 ₩3,000) 앱엔 한 푼도 없었다.
             *
             *  수입 화면 실물:
             *    "12월 1일 화"
             *    "₩3,000" / "퀘스트" / "오전 9:01"
             *    "₩3,000.00" / "3회 운행 퀘스트 · 3회 중 3회의 운행 완료"
             *  날짜·시각·금액·완료 여부가 한 자리에 다 있다.
             *
             *  ★ 완료된 것만 받는다. "3회 중 3회" 처럼 **채운 것**만 보상이고,
             *    "2 | 3" 같은 진행도는 아직 돈이 아니다.
             *  ★ 금액은 **되돌리지 않는다.** 퀘스트는 공제가 없다 — 화면이 ₩3,000 / ₩3,000.00 로
             *    소수점까지 같다. 미터 요금만 2.75% 떼고(6,000→5,835) 호출료·퀘스트는 전액이다.
             *    여기서 ÷0.9725 를 하면 없는 돈을 만든다.
             *  ★ 어느 운행에 붙일지는 **서버가 정한다**(시각에 가장 가까운 그날 운행).
             *    같은 화면이 몇 번이고 다시 그려지므로 서버가 중복도 걸러낸다. */
            if (pkg == UBER) try {
                val lines = allText.split("\n")
                /* 날짜 헤더("12월 1일 화")를 먼저 찾아둔다. 없으면 오늘로 본다. */
                var qDate = ""
                for (ln in lines) {
                    val dm = Regex("""(\d{1,2})월\s*(\d{1,2})일""").find(ln)
                    if (dm != null) {
                        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Seoul"))
                        val mo = dm.groupValues[1].toInt(); val dd = dm.groupValues[2].toInt()
                        var yr = cal.get(java.util.Calendar.YEAR)
                        // 12월 화면을 1월에 보면 작년이다 — 달이 미래면 한 해 뺀다.
                        if (mo > cal.get(java.util.Calendar.MONTH) + 1 + 1) yr -= 1
                        qDate = String.format("%04d-%02d-%02d", yr, mo, dd)
                        break
                    }
                }
                for (i in lines.indices) {
                    val done = Regex("""(\d{1,2})회\s*중\s*(\d{1,2})회의?\s*운행\s*완료""").find(lines[i]) ?: continue
                    val cur = done.groupValues[1].toIntOrNull() ?: 0
                    val goal = done.groupValues[2].toIntOrNull() ?: 0
                    if (cur <= 0 || cur != goal) continue      // 채운 것만 보상이다
                    /* 금액은 바로 앞 줄에 "₩3,000.00" 꼴로 있다. 없으면 두 줄 앞까지 본다. */
                    var amt = 0
                    for (back in 1..2) {
                        val cand = lines.getOrNull(i - back) ?: continue
                        val am = Regex("""₩\s*([0-9,]{3,9})""").find(cand) ?: continue
                        amt = am.groupValues[1].replace(",", "").toIntOrNull() ?: 0
                        if (amt > 0) break
                    }
                    if (amt !in 500..500000) continue
                    /* 시각: 금액 줄 앞뒤에서 "오전 9:01" 을 찾는다. */
                    var hhmm = ""
                    for (off in -3..3) {
                        val cand = lines.getOrNull(i + off) ?: continue
                        val tm = Regex("""오(전|후)\s*(\d{1,2}):(\d{2})""").find(cand) ?: continue
                        var hh = tm.groupValues[2].toInt()
                        if (tm.groupValues[1] == "후" && hh < 12) hh += 12
                        if (tm.groupValues[1] == "전" && hh == 12) hh = 0
                        hhmm = String.format("%02d:%02d", hh, tm.groupValues[3].toInt()); break
                    }
                    if (hhmm.isBlank() || qDate.isBlank()) continue
                    val title = Regex("""(\d{1,2}회\s*운행\s*퀘스트)""").find(lines[i])?.groupValues?.get(1)?.replace(" ", "")
                        ?: "퀘스트보상"
                    val key = "$qDate/$hhmm/$amt"
                    if (!questRewardSent.add(key)) continue
                    sendDebugLog("QUEST_REWARD", "$qDate $hhmm | ₩$amt | $title | $cur/$goal 완료")
                    postQuestReward(qDate, hhmm, amt, title)
                }
            } catch (e: Exception) {}

            /* ★★ [2026-12-01] **우버 예약콜(Uber Reserve) 추가요금을 배차 때 읽는다.**
             *
             *  대표 실물 화면(내일 07:40 평창동 → 인천공항 T2 예약):
             *    "예약 요청"
             *    "미터기 요금 + ₩9,725, Uber Taxi Airport"
             *    "2026. 12. 2., 오전 7:40"
             *    "62.5km • 67분"
             *
             *  여태 이 돈을 **운행이 끝난 뒤** 최종금액에서 역산하려 했고, 그래서 놓쳤다
             *  (11/30 전표 18,500원 = 미터 8,500 + 예약 10,000 중 10,000원이 통째로 비었다).
             *  받는 순간 화면이 금액을 그대로 말해주는데 읽지 않고 있었다.
             *
             *  ★★ **출처마다 기준이 다르다.** 대표 정리:
             *     "우버는 세금 빠진 금액이 표기되나, 미터기 매출에는 안 빠진 금액이 표기돼."
             *
             *       우버 앱 화면  →  세금 뺀 금액   ₩9,725
             *       미터기 전표   →  세금 안 뺀 금액 ₩10,000   ← **우리 매출 기준은 이쪽**
             *
             *     9,725 / 10,000 = 0.9725 (2.75% 공제).
             *     미터 요금은 기사가 미터기를 보고 직접 입력하므로 원래 공제 전이다.
             *     **우버가 주는 돈(예약·호출료)만** 화면값이 공제 후다 — 그것만 되돌리면 된다.
             *
             *     그래서 `gap == 3000 || 5000 || 10000` 으로 호출료를 맞추던 기존 방식도
             *     의심해야 한다. 화면에는 2,918 / 4,863 / 9,725 로 떴을 수 있고,
             *     그러면 그 분기는 애초에 걸릴 수가 없다. (확인 대상)
             *
             *  ★ 다만 공제율을 고정값으로 박지 않는다. 우버가 수수료를 바꾸면 조용히 틀어지고,
             *    그런 건 전표를 맞춰보기 전까지 아무도 모른다. 1,000원 단위 환원도 추측이다.
             *    그래서 지금은 **읽고 로그만 남긴다** — 화면값과 두 가지 환원값을 같이 적어두고,
             *    내일 그 운행이 실제로 얼마로 들어오는지 전표로 확인한 뒤에 기록을 붙인다.
             *    예약은 오늘 받고 운행은 내일이라, 짝짓는 단서(시각·목적지)도 그때 확인해야 한다. */
            if (pkg == UBER) try { if (BuildConfig.OWNER_AUTO_ACCEPT) tryOwnerAutoAccept(allText); checkAirportCard(allText) } catch (e: Exception) {}   // [대표 전용] 인천공항 예약 카드
            if (pkg == UBER) try {
                val rm = Regex("""미터기\s*요금\s*\+\s*₩\s*([0-9,]{3,9})""").find(allText)
                if (rm != null) {
                    val net = rm.groupValues[1].replace(",", "").toIntOrNull() ?: 0
                    if (net in 500..200000) {
                        val byRate = Math.round(net / 0.9725).toInt()          // 2.75% 공제 역산
                        val byUnit = Math.round(net / 1000.0).toInt() * 1000    // 1,000원 단위 환원
                        val whenTxt = Regex("""(\d{4}\.\s*\d{1,2}\.\s*\d{1,2}\.,?\s*오[전후]\s*\d{1,2}:\d{2})""")
                            .find(allText)?.groupValues?.get(1) ?: ""
                        val distTxt = Regex("""([0-9.]{1,6})\s*km\s*•\s*(\d{1,3})\s*분""").find(allText)?.value ?: ""
                        val key = "$net/$whenTxt"
                        /* ★ [2026-12-06] 읽기만 하고 서버로 안 보내던 것을 보낸다.
                         *  12/02·12/03·12/06 예약 10,000원이 전부 운행에 안 붙었다. 서버엔 예약을 받아
                         *  그 시각 ±40분 우버 운행에 붙이는 기능(/api/uber-reserve)이 이미 있었는데 앱이 안 불렀다.
                         *  금액은 공제 역산을 100원 단위로(9,725 → 10,000) — 서버 알림 경로와 같은 규칙이다.
                         *  시각을 못 읽은 화면은 보내지 않는다(어느 운행에 붙일지 근거가 없다). */
                        val wm = Regex("""(\d{4})\.\s*(\d{1,2})\.\s*(\d{1,2})\.,?\s*(오전|오후|AM|PM)\s*(\d{1,2}):(\d{2})""").find(allText)
                        if (wm != null && key != lastReserveKey) {
                            try {
                                var hh = wm.groupValues[5].toInt(); val pm = wm.groupValues[4] == "오후" || wm.groupValues[4] == "PM"
                                if (pm && hh < 12) hh += 12; if (!pm && hh == 12) hh = 0
                                val date = String.format("%s-%02d-%02d", wm.groupValues[1], wm.groupValues[2].toInt(), wm.groupValues[3].toInt())
                                val hm = String.format("%02d:%s", hh, wm.groupValues[6])
                                val gross = Math.round(net / 0.9725 / 100.0).toInt() * 100
                                postUberReserve(date, hm, gross, distTxt)
                                /* [2026-12-06 대표] 앱을 안 열어도 알림창에서 보이게 — 등록 즉시 1번, 1시간 전 1번 */
                                val rkm = Regex("""([0-9.]+)\s*km""").find(distTxt)?.groupValues?.get(1)?.toDoubleOrNull()
                                val rmin = Regex("""(\d+)\s*분""").find(distTxt)?.groupValues?.get(1)?.toIntOrNull()
                                try { com.callradar.app.ReserveAlert.remember(this, date, hm, rkm, rmin) } catch (e: Exception) {}   // [2026-12-07] 보기만 한 예약은 알리지 않는다 — 확정 알림(CallCaptureService)이 알린다
                            } catch (e: Exception) {}
                        }
                        if (key != lastReserveKey) {
                            lastReserveKey = key
                            sendDebugLog("UBER_RESERVE",
                                "화면 ₩$net | 공제역산 ₩$byRate | 천원환원 ₩$byUnit" +
                                (if (whenTxt.isNotBlank()) " | $whenTxt" else "") +
                                (if (distTxt.isNotBlank()) " | $distTxt" else ""))
                        }
                    }
                }
            } catch (e: Exception) {}

            if (pkg == UBER) try {
                val qm = Regex("""(\d{1,3})\s*\|\s*(\d{1,3})""").find(allText)
                if (qm != null && allText.contains("퀘스트")) {
                    val cur = qm.groupValues[1].toIntOrNull() ?: -1
                    val goal = qm.groupValues[2].toIntOrNull() ?: -1
                    if (cur in 0..999 && goal in 1..999 && cur <= goal) {
                        val reward = Regex("""₩\s*([0-9,]{3,9})""").find(allText)?.groupValues?.get(1) ?: ""
                        val more = Regex("""(\d{1,2})회\s*더""").find(allText)?.groupValues?.get(1) ?: ""
                        /* 퀘스트 이름도 받아 적는다 — '피크 타임 퀘스트'처럼 종류가 여럿이고,
                         *  보상 조건이 이름마다 다르다. 이름 없이 숫자만 모으면 나중에 못 가른다. */
                        val qname = Regex("""([^\n]{0,12}퀘스트)""").find(allText)?.groupValues?.get(1)?.trim() ?: "퀘스트"
                        val key = "$cur/$goal/$reward/$qname"
                        if (key != lastQuestKey) {
                            lastQuestKey = key
                            sendDebugLog("QUEST_SEEN",
                                "우버 | $qname | $cur/$goal" +
                                (if (more.isNotBlank()) " | ${more}회 더" else "") +
                                (if (reward.isNotBlank()) " | ₩$reward" else "") +
                                (if (cur == goal) " | 달성" else ""))
                        }
                    }
                }
            } catch (e: Exception) {}

            run {
                val pickupHint = allText.contains("님 픽업") ||      // 우버
                    allText.contains("픽업하러") || allText.contains("손님에게")   // 카카오·티머니 추정(확인 대상)
                if (pickupHint) {
                    /* ★ 트립이 바뀌면 거리도 함께 버린다.
                     *  안 버리면 앞 콜 5.0km 뒤에 3.0km 콜이 와도 `3.0 > 5.0` 이 거짓이라
                     *  **앞 콜 거리가 그대로 남는다.** 최대값을 쓰는 방식의 함정이다. */
                    if (pickupTripId != lastTripId) {
                        pickupTripId = lastTripId; pickupLogged = 0
                        pickupKmMax = -1.0; pickupMinMax = -1; pickupGoneLogged = false
                        uberCallAt = 0L
                    }
                    // 우버: 새 콜의 픽업 안내를 처음 본 순간 = 콜을 잡은 순간. 그 자리를 수락 지점으로 남긴다.
                    if (pkg == UBER && uberCallAt == 0L) {
                        val ula = LocationTrackingService.currentLat; val ulo = LocationTrackingService.currentLng
                        if (ula != 0.0 || ulo != 0.0) { uberCallLat = ula; uberCallLng = ulo; uberCallAt = System.currentTimeMillis() }
                    }
                    val eta = parsePickupEta(allText)
                    if (eta != null && eta.second > pickupKmMax) { pickupKmMax = eta.second; pickupMinMax = eta.first }
                    pickupHintSeen = true; pickupSeenAt = System.currentTimeMillis()
                    if (pickupLogged < 2) {
                        pickupLogged++
                        /* ★★ [2026-12-01] **화면 원문은 문구 조사용 계정에서만 보낸다.**
                         *
                         *  대표 제안: "빌드 올리고 다른 유저한테 데이터를 긁어모으는 건 어때?"
                         *  맞는 방향이다 — 혼자 하루 8건 vs 70명이 하루 수백 건이다.
                         *  다만 이 로그는 화면 글자 300자를 서버로 보낸다. 승객 이름은 지웠지만
                         *  도로명·주소가 그대로 들어가고, 70명이면 하루 수백 건이 쌓인다.
                         *  2026-11-08 에 이 표로 남의 카톡 대화가 들어온 사고가 있었다 —
                         *  같은 길을 70명 규모로 열 수는 없다.
                         *
                         *  숫자(거리·분·트립유무)는 전원에게서 모은다. 그건 개인을 가리키지 않고,
                         *  픽업 거리 분포를 내는 데 필요한 전부다.
                         *  화면 원문은 내가 문구를 맞출 때만 필요하고 폰 하나면 충분하다. */
                        val head = "$lastPlatform | 트립=${if (lastTripId > 0) "#$lastTripId" else "없음"} | " +
                                   "${pickupKmMax}km ${pickupMinMax}분"
                        if (isScreenProbeAccount()) {
                            val masked = allText
                                .replace(Regex("""[^\n]{1,24}님\s*픽업"""), "○○님 픽업")
                                .replace(Regex("""[^\n]{1,24}님[을\s]"""), "○○님 ")
                            sendDebugLog("PICKUP_SEEN", head + "\n" + masked.take(300))
                        } else {
                            sendDebugLog("PICKUP_SEEN", head)
                        }
                    }
                } else if (pickupHintSeen && !pickupGoneLogged) {
                    /* ★ 트립당 **한 번만** 보낸다.
                     *  픽업 안내는 창이 바뀔 때마다 보였다 안 보였다 한다(오늘 MULTI_WINDOW 1,600건).
                     *  막지 않으면 그 전환마다 서버로 날아간다 — 로그 폭증이고, 화면 글자가
                     *  섞인 로그라 쌓일수록 개인정보 위험도 같이 커진다. */
                    pickupHintSeen = false; pickupGoneLogged = true
                    sendDebugLog("PICKUP_GONE",
                        "$lastPlatform | 트립=${if (lastTripId > 0) "#$lastTripId" else "없음"} | " +
                        "픽업 ${pickupKmMax}km — 출발지는 건드리지 않음")
                }
            }

            /* [2026-12-07] 경유지 콜 관측 — 우버 화면에 '경유지'가 보이면 트립 유무와 함께 남긴다.
             *  대표 실측: 경유지 콜은 손님이 타도 기록이 안 되고 '경유지 확인' 때 처음 기록됐다.
             *  아래 isUberStopTripScreen 으로 탑승 시점에 잡게 했고, 이 로그로 실제 문구를 확인한다. */
            if (pkg == UBER && allText.contains("경유지")) {
                val st = "트립=${if (lastTripId > 0) "#$lastTripId" else "없음"} | 활성=$isActiveCallScreen"
                if (st != lastStopLogKey) {
                    lastStopLogKey = st
                    if (isScreenProbeAccount()) {
                        val masked = allText.replace(Regex("""[^\n]{1,24}님"""), "○○님")
                        sendDebugLog("UBER_STOP_SEEN", st + "\n" + masked.take(300))
                    } else {
                        sendDebugLog("UBER_STOP_SEEN", st)
                    }
                }
            }

            if (!isActiveCallScreen) {
                Log.d(TAG, "콜 화면 아님 -> 무시")
                return
            }

            // 화면 텍스트로 탑승 감지 (우버 등 클릭 대신 화면표시 방식 커버).
            // [정확도 수정] 카카오T "손님 탑승"은 픽업 가는 중에도 화면에 뜨는 '버튼 글자'라 오탐 → 제외.
            //   [정확도 수정2] '승객 탑승'도 티머니고가 픽업 가는 중 버튼으로 띄워서 오탐 → 화면글자에서 제외.
            //   카카오T '손님 탑승'/티머니고 '승객 탑승'은 실제 '클릭'(위 분기)에서만 탑승 처리.
            //   여기선 이미 목적지행 운행에 진입한 확실한 신호만: 우버 '탑승 완료', 카카오T '밀어서 운행종료'.
            if (!passengerBoarded && lastTripId > 0 && (
                    allText.contains("탑승 완료") ||
                    allText.contains("밀어서 운행종료"))) {
                passengerBoarded = true; autoBoarded = true
                Log.d(TAG, "✅ 화면에서 탑승 감지(운행상태) → 취소방지 활성 + 출발지 재설정")
                restampOriginAtBoarding()
            }


            // [v93] 미출근 상태에선 LocationTrackingService가 꺼져 있다(신고한 대로 근무 중에만 수집).
            //  그런데 자동출근은 바로 이 상황 — 미출근인데 콜이 잡힌 순간 — 을 위해 있는 기능이다.
            //  좌표가 없거나 낡았으면 여기서 서비스를 깨우고 즉시 1회 위치를 받아 출발지를 메운다.
            //  (아래 '좌표없음/스테일 → return' 방어는 그대로 둔다. 유령 트립을 막는 장치라 없애면 안 된다.)
            if (LocationTrackingService.currentLat == 0.0 ||
                System.currentTimeMillis() - LocationTrackingService.lastLocationTime > 5 * 60 * 1000L) {
                ensureWorkStarted()          // 근무를 먼저 켠다 → 아래 서비스가 게이트에 걸리지 않는다
                wakeLocationForCall()
            }
            val curLat = LocationTrackingService.currentLat
            val curLng = LocationTrackingService.currentLng
            val locationAge = System.currentTimeMillis() - LocationTrackingService.lastLocationTime
            if (curLat == 0.0 && curLng == 0.0) {
                Log.d(TAG, "GPS 아직 없음")
                sendDebugLog("GPS_FAIL", "좌표없음")
                return
            }
            if (locationAge > 5 * 60 * 1000L) {
                Log.d(TAG, "GPS 스테일 (${locationAge/1000}초)")
                sendDebugLog("GPS_FAIL", "스테일 ${locationAge/1000}초")
                return
            }

            // [v100] 우버 미터 입력창 직후엔 새 트립을 만들지 않는다(창 재렌더로 헛 트립 방지).
            //  다음 콜은 기사가 픽업하러 이동해 화면이 바뀐 뒤에 정상적으로 생성된다.
            if (System.currentTimeMillis() < uberMeterScreenUntil && allText.contains("미터 요금만 입력")) {
                return
            }
            if (lastTripId <= 0 || forceNewTripOnNextScan) {
                tripPlatform = lastPlatform
                sendDebugLog("TRIP_START", "$lastPlatform | lat=$curLat lng=$curLng")
                // [2026-11-27] 지난번에 못 지운 취소 운행을 여기서 한 번 치운다.
                //  새 콜이 잡히는 순간이면 전파가 돌아와 있을 가능성이 가장 높다.
                try { retryFailedDeletes() } catch (e: Exception) {}
                createNewTripWithGps(curLat, curLng)
            } else {
                // [v3.1x] 운행 중 플랫폼 전환 금지
                // 기사는 카카오T/티머니고(/우버)를 동시에 켜두고 먼저 잡히는 콜을 받음.
                // → 운행 중 반대편 앱의 대기화면이 스치는 일이 흔함.
                // 예전 코드는 이때 FORCE_END + finalizeCurrentTrip(0) 으로 트립을 0원 마감하고
                // 새 트립을 만들어 한 운행이 둘로 갈리고 금액이 유실됐다(티머니 금액 미입력 원인).
                // 진짜 새 콜은 완료신호(TRIP_END)로 lastTripId=-1 이 되어 위 분기에서 자연히 생성되고,
                // 완료를 놓쳐도 MAX_TRIP_DURATION(90분) 타임아웃이 있다.
                if (lastPlatform != tripPlatform) {
                    Log.d(TAG, "다른 플랫폼 화면 스침: $tripPlatform ← $lastPlatform (트립 유지)")
                }

                val dist = distanceMeters(originLat, originLng, curLat, curLng)
                if (dist > 300) {
                    refreshTripDestination(lastTripId, curLat, curLng)
                }
                // 금액 캐싱: 화면에 요금 보이면 기억 (우버·카카오 등 완료화면 전환 대비)
                if (lastTripId > 0) {
                    val fare = extractFare(lines, pkg)
                    if (fare > 0) lastDetectedFare = fare
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "택시앱 오류: ${e.message}")
        } finally {
            isProcessingTaxiScreen = false
        }
    }

    private fun createNewTripWithGps(lat: Double, lng: Double) {
        if (isSendingTrip) return
        if (tripStartedAt > 0 && System.currentTimeMillis() - tripStartedAt < 5000) return  // 5초 내 중복 방지
        if (lastTripId > 0) {
            // [R1] 유령 자동회복이면 캐시요금으로 마감(추후 결제화면 뜨면 FARE_FIX가 보정), 아니면 기존대로 0
            val carryFare = if (forceNewTripOnNextScan) lastDetectedFare else 0
            Log.d(TAG, "⚠️ 이전 트립 #$lastTripId 미종료, 강제 마감")
            sendDebugLog("FORCE_END", "#$lastTripId | 새콜시작으로 강제종료(${carryFare}원)")
            finalizeCurrentTrip(carryFare)
            Thread.sleep(500)
        }
        forceNewTripOnNextScan = false  // [R1] 소비(한 번만)
        try { getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            .edit().putLong("last_trip_at", System.currentTimeMillis()).apply() } catch (e: Exception) {}
        isSendingTrip = true
        tripStartedAt = System.currentTimeMillis()
        passengerBoarded = false; autoBoarded = false; boardedAtSent = false  // 새 운행 시작 → 탑승 플래그 리셋(공차부터)
        uberPayType = null   // [유저592] 새 운행 → 이전 콜의 결제수단 판정이 남지 않게 초기화
        pendingToll = 0      // [통행료] 앞 운행의 통행료가 다음 운행에 딸려붙지 않게 초기화
        pendingPromo = 0     // [호출료] 같은 이유 — 앞 콜의 호출료가 다음 콜에 묻어가면 안 된다
        // [2026-11-25] 앞 트립의 타이핑 기록도 지운다. 안 지우면 이어타기 판정이 엉뚱한 트립에서 돈다.
        uberTypedAt = 0L; uberTypedTrip = -1; uberTypedFare = 0
        if (carryBoardToNextTrip) { passengerBoarded = true; autoBoarded = true; carryBoardToNextTrip = false }  // [R1] 유령 마감 후 이어진 새 트립은 이미 탑승상태 → 취소방지 유지
        if (lastPlatform == UBER) { passengerBoarded = true; autoBoarded = true }  // [v53 #124] 우버는 배차=이미 운행(픽업신호 없음) → 즉시 실차 태깅(회색 궤적/실차거리 누락 방지)
        originRestamped = false   // 새 운행 → 출발지 재설정 대기
        /* ★ [2026-11-30] 콜을 수락한 순간의 위치를 따로 보관한다.
         *  originLat/Lng 는 탑승 때 픽업지점으로 덮어써지므로, 그 전 값을 여기 남긴다. */
        callLat = lat; callLng = lng
        // [2026-12-03] 우버는 탑승 때 운행이 생긴다 → 픽업 안내를 처음 본 지점(40분 이내)을 수락 지점으로.
        if (lastPlatform == UBER && uberCallAt > 0L && System.currentTimeMillis() - uberCallAt < 40 * 60_000L) {
            callLat = uberCallLat; callLng = uberCallLng
        }
        uberCallAt = 0L
        /* ★★ [2026-11-30] 픽업 값을 **지우지 않는다.**
         *
         *  처음엔 새 트립이니 깨끗이 지웠다. 그런데 대표 설명대로라면 우버는
         *  ("콜 잡으면 녹색, 손님 태우면 빨강") 트립이 **탑승 때** 생기고,
         *  픽업은 그 **전에** 끝난다. 여기서 지우면 방금 모은 거리가 그대로 사라져
         *  픽업 거리가 100% 유실된다 — 로그만 보고 "기능이 안 돈다"고 또 헤맬 뻔했다.
         *
         *  대신 **신선한 값만** 넘긴다(30분). 앞 콜 picked 값이 몇 시간 뒤 새 트립에
         *  붙는 걸 막는다. 트립 번호는 서버 응답 뒤에 정해지므로 거기서 이어붙인다. */
        val pickupFresh = pickupKmMax >= 0 && System.currentTimeMillis() - pickupSeenAt < 30 * 60_000L
        if (!pickupFresh) { pickupKmMax = -1.0; pickupMinMax = -1 }
        pickupHintSeen = false; pickupGoneLogged = false; pickupTripId = -1
        lastUberWrittenFare = 0   // [우버0원수정] 새 트립 → 서버기록값 추적 초기화
        if (recentFinalTripId > 0 && recentFinalFare <= 0 && recentFinalPlat.contains("카카오") &&
            System.currentTimeMillis() - recentFinalAt < 300000L) {
            carryZeroTripId = recentFinalTripId; carryZeroAt = recentFinalAt
        }
        recentFinalTripId = -1    // [#4116] 새 운행 시작 → 이전 마감 요금갱신 추적 종료(교차오염 방지)
        ensureWorkStarted()       // [근무 자동출근] 자동기록만 써도 근무세션이 시작/재개되게
        originLat = lat
        originLng = lng
        Thread {
            try {
                // [v53] 화면주소 파싱 제거 — 트립 생성 위치 GPS 역지오코딩(탑승 순간 restamp로 픽업 확정).
                val oName = reverseGeocode(lat, lng) ?: ""
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null)
                // [자동기록 배지] 출발/현재 동을 prefs에 저장 → 플로팅이 읽어 '출발동→현재동' 표시(추가 네트워크 0).
                prefs.edit().putString("auto_origin_dong", oName).putString("auto_cur_dong", oName).apply()
                val now = Date()
                val startedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.KOREA).format(now)

                val db = LocalTripDatabase.getInstance(this)
                /* ★ [멱등키 누락] 2026-10-06 실측으로 찾은 결함. 여기 savePending 호출이
                 *  client_uuid 인자를 안 넘기고 있었다(savePending 의 기본값 null).
                 *
                 *  무슨 일이 벌어졌나:
                 *   ① 이 줄이 '출발=도착, 좌표 동일' placeholder 행을 pending 으로 남긴다(정상 — 도착지·요금은
                 *      운행이 끝나면 PUT /api/trips/{id} 가 채운다).
                 *   ② 바로 아래 POST /api/trips 가 실패하면(콜드스타트·토큰·네트워크) markSynced 가 안 돌아
                 *      이 행이 pending 으로 영구 잔류한다.
                 *   ③ LocalTripDatabase.syncPendingTrips 가 그 행을 /api/trips/manual 로 보낸다.
                 *   ④ client_uuid 가 NULL 이라 서버의 ON CONFLICT (user_id, client_uuid) 멱등이 발동하지
                 *      못한다 → sync 가 돌 때마다 같은 행이 **새 트립으로 또** 들어간다.
                 *
                 *  실측 피해: 기사 #1097 이 3일간 456건 중 445건(97.6%)을 이 경로로 만들었고,
                 *  그대로 전체 기사 랭킹 1위(week_trips 454)에 올라가 있었다.
                 *  "같은 분에 11건"은 배차 11번이 아니라 **sync 11번**이었다.
                 *
                 *  여기서 키를 넘기면 ④가 막힌다. ②③ 자체는 설계된 오프라인 큐라 그대로 둔다 —
                 *  운행 기록을 잃지 않는 쪽이 맞고, 키가 있으면 몇 번 재전송돼도 한 행이다. */
                val cuid = java.util.UUID.randomUUID().toString()
                val localId = db.savePending(userId, lastPlatform, oName, oName, lat, lng, lat, lng, startedAt, cuid)
                lastLocalTripId = localId

                try {
                    val json = JSONObject().apply {
                        put("user_id", userId); put("platform", lastPlatform)
                        put("naviApp", lastNaviApp)
                        put("depLat", lat); put("depLng", lng)
                        put("destName", oName); put("destLat", lat); put("destLng", lng)
                        put("originName", oName)
                        put("time", SimpleDateFormat("HH:mm", Locale.KOREA).format(now))
                        put("dayOfWeek", SimpleDateFormat("E", Locale.KOREA).format(now))
                        put("date", SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(now))
                        put("timestamp", tripStartedAt)
                    }
                    val conn = (URL("$SERVER_URL/api/trips").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                        requestMethod = "POST"; setRequestProperty("Content-Type", "application/json")
                        doOutput = true; connectTimeout = 30000; readTimeout = 30000
                    }
                    conn.outputStream.write(json.toString().toByteArray())
                    val resJson = JSONObject(conn.inputStream.bufferedReader().readText())
                    lastTripId = resJson.optInt("id", -1)
                    activeTripId = lastTripId; activeTripStartedAt = System.currentTimeMillis()  // [v3.1x]
                    if (lastTripId > 0) {
                        db.markSynced(localId, lastTripId)
                        saveTripState()   // [103-2] 앱이 죽어도 이 운행을 이어받을 수 있게
                        Log.d(TAG, "🚕 새 트립: #$lastTripId | $oName | $lastPlatform")
                        sendDebugLog("TRIP_START", "#$lastTripId | $lastPlatform | 출발 $oName")
                        if (carryPendingFare > 0) {
                            val cf = carryPendingFare; val cs = carryStartAt
                            carryPendingFare = 0; carryStartAt = 0L
                            lastDetectedFare = cf
                            uberTypedTrip = lastTripId; uberTypedAt = System.currentTimeMillis(); uberTypedFare = cf
                            updateTripFare(lastTripId, cf)
                            if (cs > 0L) putCarryTimes(lastTripId, cs)
                            boardedAtSent = true   // 아래 markBoardedAtNow 가 '지금'으로 덮지 않게
                            sendDebugLog("UBER_CARRY_NEW", "#$lastTripId | 새손님 ${cf}원 운행 생성")
                        }
                        if (lastPlatform == UBER && !boardedAtSent) { boardedAtSent = true; markBoardedAtNow(lastTripId) }  // [v53 #124] 우버 실차 시작시각 즉시 기록(실차율 정확도)
                        /* ★ 트립 생성 전에 모은 픽업 거리를 이 트립 것으로 넘긴다(위 주석 참고). */
                        if (pickupKmMax >= 0) {
                            pickupTripId = lastTripId
                            sendDebugLog("PICKUP_CARRY", "#$lastTripId | 트립 생성 전에 본 픽업 ${pickupKmMax}km ${pickupMinMax}분 인계")
                        }

                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    Log.e(TAG, "서버 전송 실패: ${e.message}")
                    lastTripId = -1; activeTripId = -1  // [v3.1x]
                }
                lastSentDest = oName
                lastSentTime = System.currentTimeMillis()
                // 타이머 시작
                Handler(Looper.getMainLooper()).post { startDestUpdateTimer() }
            } catch (e: Exception) {
                Log.e(TAG, "트립 생성 실패: ${e.message}")
            } finally {
                isSendingTrip = false
            }
        }.start()
    }

    private fun refreshTripDestination(tripId: Int, lat: Double, lng: Double) {
        if (tripDestUpdateInFlight) return
        tripDestUpdateInFlight = true
        Thread {
            try {
                // [v53] 화면주소 파싱 제거 — GPS 역지오코딩만.
                val destName = reverseGeocode(lat, lng)
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null)
                // [자동기록 배지] 현재 위치 동 갱신(30초 주기) → 플로팅이 실시간 표시.
                if (!destName.isNullOrEmpty()) prefs.edit().putString("auto_cur_dong", destName).apply()
                // [v92] 지오코딩이 실패해도 좌표는 보낸다. 이름을 못 얻은 것과
                //  '어디서 내렸는지 모른다'는 건 다른 얘기다. (마감 로직과 동일한 수정)
                val json = JSONObject().apply {
                    put("user_id", userId)
                    if (!destName.isNullOrEmpty()) put("destination", destName)
                    put("dest_lat", lat); put("dest_lng", lng)
                }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 30000; readTimeout = 30000
                }
                conn.outputStream.write(json.toString().toByteArray())
                conn.responseCode
                Log.d(TAG, "📍 목적지 갱신: #$tripId -> $destName")
                conn.disconnect()
                // [귀로내비] 목적지 확정 → 복귀 전망 알림(트립당 1회, 좌표 기준 — 동명이역 방지).
                //  이름을 못 얻었으면 알릴 내용이 없으니 생략한다(좌표 저장은 위에서 이미 끝냄).
                if (!destName.isNullOrEmpty()) announceReturnOutlook(tripId, destName, lat, lng)
            } catch (e: Exception) {
                Log.e(TAG, "목적지 갱신 실패: ${e.message}")
            } finally {
                tripDestUpdateInFlight = false
            }
        }.start()
    }

    // [귀로내비] 목적지 확정 시 복귀 전망을 알림으로 — "도착지 다음 콜 평균 N분 · 근처 더 나은 곳".
    //  트립당 1회만(재갱신 시 중복 방지). 서버 기여 게이트(locked)면 조용히 생략. 실패는 무시(운행 방해 금지).
    private val outlookAnnounced = HashSet<Int>()
    private fun announceReturnOutlook(tripId: Int, destName: String, dLat: Double = Double.NaN, dLng: Double = Double.NaN) {
        if (tripId <= 0 || destName.isBlank()) return
        synchronized(outlookAnnounced) { if (!outlookAnnounced.add(tripId)) return }
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", "") ?: return@Thread
                if (userId.isEmpty()) return@Thread
                val dong = destName.trim().split(" ")[0]
                // [동명이역] 목적지 좌표 전달 → 서버가 좌표 3km 기준으로 통계(신사동 강남/은평 혼선 방지)
                val coordQ = if (!dLat.isNaN() && !dLng.isNaN()) "&lat=$dLat&lng=$dLng" else ""
                val body = (URL("$SERVER_URL/api/return-outlook/$userId?dest=" + java.net.URLEncoder.encode(dong, "UTF-8") + coordQ).openConnection()
                    .apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection)
                    .apply { connectTimeout = 8000; readTimeout = 20000 }.inputStream.bufferedReader().readText()
                val o = org.json.JSONObject(body)
                if (o.optBoolean("locked")) return@Thread
                val gap = o.optDouble("avgGap", -1.0)
                val nb = o.optJSONArray("nearby")
                // [유저지시⑩] 이 동+시간대 데이터 없으면 어설픈 수치 금지 — 근처(3km) 실측 추천이 있으면 그것만, 그것도 없으면 침묵.
                var txt: String
                if (gap > 0) {
                    txt = "$dong 도착 후 다음 콜까지 평균 ${gap.toInt()}분"
                    if (nb != null && nb.length() > 0) {
                        val e = nb.getJSONObject(0)
                        if (e.optDouble("gap", 99.0) < gap - 3) txt += " · 더 나은 곳: ${e.optString("name")} ${e.optDouble("gap",0.0).toInt()}분(${e.optDouble("km",0.0)}km)"
                    }
                } else if (nb != null && nb.length() > 0) {
                    val e = nb.getJSONObject(0)
                    txt = "$dong 데이터 없음 · 근처 추천: ${e.optString("name")} ${e.optDouble("gap",0.0).toInt()}분(${e.optDouble("km",0.0)}km)"
                    if (nb.length() > 1) { val e2 = nb.getJSONObject(1); txt += " / ${e2.optString("name")} ${e2.optDouble("gap",0.0).toInt()}분" }
                } else return@Thread
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                    nm.createNotificationChannel(android.app.NotificationChannel("callradar_outlook", "귀로 전망", android.app.NotificationManager.IMPORTANCE_DEFAULT))
                    val n = android.app.Notification.Builder(this, "callradar_outlook")
                        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                        .setContentTitle("🧭 귀로 전망")
                        .setContentText(txt)
                        .setStyle(android.app.Notification.BigTextStyle().bigText(txt))
                        .setAutoCancel(true)
                        .build()
                    nm.notify(7777, n)
                }
                Log.d(TAG, "🧭 귀로 전망 알림: $txt")
            } catch (e: Exception) { Log.d(TAG, "귀로 전망 생략: ${e.message}") }
        }.start()
    }

    // [#4 실차율] 탑승 시각(boarded_at)만 즉시 서버에 기록 — 출발지 재설정(거리 조건)과 무관하게 실차 시작시각 확보.
    private fun markBoardedAtNow(tripId: Int) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null)
                val json = JSONObject().apply {
                    put("user_id", userId)
                    put("boarded_at", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date()))
                }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 12000; readTimeout = 12000
                }
                conn.outputStream.write(json.toString().toByteArray()); conn.responseCode; conn.disconnect()
                Log.d(TAG, "🕒 boarded_at 즉시기록: #$tripId")
            } catch (e: Exception) {}
        }.start()
    }

    // [정확도] 실제 손님 탑승 순간 = 진짜 픽업 지점. 출발지(좌표+이름)를 여기로 1회 재설정.
    //   콜수락~탑승 사이 빈 이동이 출발지로 잘못 찍히던 문제(#4) 해결. 실차 궤적/배지의 출발동도 픽업 기준이 됨.
    /**
     * 우버 화면에서 픽업까지 (분, km) 를 읽는다. 없으면 null.
     *
     * 실측 원문(14일 로그):
     *   "...오프라인으로 전환할 수 없습니다\n운행 플래너\n3분\n0.7km\n정화님 픽업\n목차..."
     *   "...운행 플래너\n0분\n0km\n郁崴님 픽업..."
     *
     * ★ 「님 픽업」 **앞**에 붙은 분/km 만 받는다. 같은 화면에 "90 m", "15 m" 같은
     *   도로 안내(다음 회전까지)가 따로 있어서, 화면 전체에서 아무 숫자나 긁으면 그걸 집는다.
     *   순서(분 → km → 님 픽업)가 일정하므로 그 덩어리만 정규식으로 묶는다.
     */
    private fun parsePickupEta(allText: String): Pair<Int, Double>? {
        val m = Regex("""(\d{1,3})\s*분\s*\n\s*([\d.]{1,6})\s*km[\s\S]{0,40}?님\s*픽업""")
            .find(allText) ?: return null
        val mins = m.groupValues[1].toIntOrNull() ?: return null
        val km = m.groupValues[2].toDoubleOrNull() ?: return null
        // 100km 넘는 픽업은 없다. 파싱이 엉뚱한 걸 집었다는 뜻이라 버린다.
        if (km < 0 || km > 100 || mins < 0 || mins > 300) return null
        return mins to km
    }

    /* [2026-12-07] 우버 경유지 콜의 '운행 중' 화면.
     *  경유지가 있으면 탑승 뒤 화면이 경유지 안내(경유지 도착/경유지까지 등)로 바뀌어
     *  기존 신호(탑승 완료·운행 시작·요금 입력하기)가 안 떴다 → 경유지 확인 때에야 트립이 생겼다.
     *  '경유지'가 보이면 운행 중으로 보되, 콜 카드와 픽업 구간은 뺀다(거기도 '경유지 1곳'이 보인다).
     *    · 콜 카드: '콜 수락' 버튼 / '매칭' 진행
     *    · 픽업 가는 중: '○○님 픽업'
     *    · 대기 홈: '온라인 상태입니다' / '운행 요청을 찾고 있습니다'
     *    · 지난 운행 보기: 운행 리스트 / 운행 내역 / 수입 동향 / 영수증 */
    private fun isUberStopTripScreen(allText: String): Boolean =
        allText.contains("경유지") &&
            !allText.contains("콜 수락") && !allText.contains("매칭") &&
            !allText.contains("님 픽업") &&
            !allText.contains("온라인 상태입니다") && !allText.contains("운행 요청을 찾고") &&
            // 지난 운행 보기(운행 리스트·수입·영수증)에도 '경유지'가 찍힌다 — 그걸로 유령 트립을 만들면 안 된다
            !allText.contains("운행 리스트") && !allText.contains("운행 내역") &&
            !allText.contains("수입 동향") && !allText.contains("영수증")

    /**
     * 화면 원문을 로그로 보내도 되는 계정인가.
     *
     * 화면 글자에는 도로명·주소가 섞이고, 드물게 다른 앱 화면이 들어온다(2026-11-08 사고).
     * 그래서 **문구를 맞춰야 하는 계정에서만** 원문을 보낸다. 나머지 기사에게서는
     * 숫자만 모은다 — 분포를 내는 데는 그걸로 충분하고, 개인을 가리키지 않는다.
     */
    private fun isScreenProbeAccount(): Boolean = try {
        val p = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        p.getString("user_id", "") == "1" || p.getBoolean("screen_probe", false)
    } catch (e: Exception) { false }

    /**
     * 퀘스트 보상을 서버에 보낸다. 어느 운행에 붙일지는 **서버가 정한다** —
     * 그 시각에 가장 가까운 그날 운행이고, 이미 promo 가 있으면 붙이지 않는다.
     * 금액은 그대로 보낸다(퀘스트는 공제가 없다).
     */
    /** 우버 예약 → 서버 보관. 붙이는 건 서버가 운행이 생긴 뒤 한다(±40분). 같은 예약은 서버가 한 번만 받는다. */
    private fun postUberReserve(date: String, hhmm: String, amount: Int, dist: String) {
        questPostExec.execute {
            try {
                val uid = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") ?: ""
                if (uid.isBlank() || amount !in 500..200000) return@execute
                val km = Regex("""([0-9.]+)\s*km""").find(dist)?.groupValues?.get(1)?.toDoubleOrNull()
                val mn = Regex("""(\d+)\s*분""").find(dist)?.groupValues?.get(1)?.toIntOrNull()
                val json = JSONObject().apply {
                    put("user_id", uid); put("date", date); put("time", hhmm); put("amount", amount)
                    if (km != null) put("km", km); if (mn != null) put("min", mn)
                }
                val conn = (URL("$SERVER_URL/api/uber-reserve").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "POST"; setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 8000; readTimeout = 8000
                }
                conn.outputStream.write(json.toString().toByteArray()); conn.responseCode; conn.disconnect()
                sendDebugLog("UBER_RESERVE_SENT", "$date $hhmm ₩$amount")
            } catch (e: Exception) {}
        }
    }

    private fun postQuestReward(date: String, hhmm: String, amount: Int, title: String) {
        questPostExec.execute {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val uid = prefs.getString("user_id", "") ?: ""
                if (uid.isBlank()) return@execute
                val json = JSONObject().apply {
                    put("user_id", uid); put("date", date); put("time", hhmm)
                    put("amount", amount); put("title", title)
                }
                val conn = (URL("$SERVER_URL/api/quest-reward").openConnection().apply {
                    com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply {
                    requestMethod = "POST"; setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 12000; readTimeout = 12000
                }
                conn.outputStream.write(json.toString().toByteArray())
                val code = conn.responseCode
                val body = try { conn.inputStream.bufferedReader().readText() } catch (e: Exception) { "" }
                conn.disconnect()
                sendDebugLog("QUEST_POST", "$date $hhmm ₩$amount → $code ${body.take(120)}")
                /* 서버가 "못 붙였다"고 하면 보낸 기록을 지운다 — 다음 화면에서 다시 시도한다. */
                if (body.contains("\"ok\":false")) questRewardSent.remove("$date/$hhmm/$amount")
            } catch (e: Exception) {
                questRewardSent.remove("$date/$hhmm/$amount")
                sendDebugLog("QUEST_POST", "실패: ${e.message}")
            }
        }
    }

    private fun restampOriginAtBoarding() {
        if (lastTripId <= 0) return
        // [#4 실차율] 탑승 순간 boarded_at을 즉시 1회 전송 — 픽업이 코앞(<120m)이라 아래 출발지 재설정이 보류돼도
        //   실차 시작시각은 반드시 남게(예전엔 120m 이동해야만 boarded_at이 나가 근접픽업은 실차=0으로 왜곡).
        if (!boardedAtSent) { boardedAtSent = true; markBoardedAtNow(lastTripId) }
        if (originRestamped) return
        val lat = LocationTrackingService.currentLat
        val lng = LocationTrackingService.currentLng
        if (lat == 0.0 && lng == 0.0) return   // GPS 아직 준비 안 됨 → 다음 프레임에 재시도(플래그 안 세움)
        // [준비(pending) 모드 / 다중플랫폼 겹침]
        //  우버·카카오는 '미리받기'로 앞 운행 도착 전에 다음 콜이 배정됨. 앞 운행 끝난 자리(하차 지점)에
        //  이미 떠 있던 '탑승' 버튼이 눌려도, 기사는 아직 새 픽업으로 안 갔다. 그때 출발지를 확정하면
        //  '직전 하차 자리'가 출발지로 잘못 찍힌다(#4120/#4122). → 트립 생성지점에서 충분히 이동(≈새 픽업까지
        //  실제로 감)했을 때만 출발지 확정. 아직이면 보류하고 다음 탑승 신호에 재시도한다.
        //  (originLat/Lng는 확정 전까진 '트립 생성 위치'이므로 그로부터의 이동거리로 판단. 단독 콜은 픽업까지
        //   보통 이동하므로 정상 동작하고, 픽업이 코앞이면 이동<120m라 생성위치=픽업이라 문제없다.)
        if (distanceMeters(originLat, originLng, lat, lng) < 120.0) {
            /* ★ [2026-12-03] 콜 잡은 자리 근처(120m 안)에서 바로 태운 운행은 출발지를 다시 찍을 필요가 없지만,
             *  예전엔 **픽업 기록까지 같이 버렸다**(카카오 픽업 기록률이 낮던 한 이유). 출발지는 그대로 두고
             *  수락 지점·픽업 거리만 한 번 보낸다. 재시도 동작(아직 도착 전일 수 있음)은 그대로다. */
            if (nearPickupSentTrip != lastTripId && passengerBoarded && (callLat != 0.0 || callLng != 0.0)) {
                nearPickupSentTrip = lastTripId
                val tid = lastTripId; val km = Math.round(distanceMeters(callLat, callLng, lat, lng) / 10.0) / 100.0
                val cla = callLat; val clo = callLng
                Thread {
                    try {
                        val uid = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", null) ?: return@Thread
                        val js = JSONObject().apply { put("user_id", uid); put("call_lat", cla); put("call_lng", clo); put("pickup_km", km); put("pickup_src", "gps") }
                        val c = (URL("$SERVER_URL/api/trips/$tid").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                            requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 15000; readTimeout = 15000 }
                        c.outputStream.write(js.toString().toByteArray()); c.responseCode; c.disconnect()
                    } catch (e: Exception) {}
                }.start()
            }
            return  // 아직 새 픽업 도착 전 → 보류(재시도)
        }
        originRestamped = true
        originLat = lat; originLng = lng
        val tripId = lastTripId
        Thread {
            try {
                // [v53] 화면주소 파싱 제거 — 탑승 순간 GPS = 진짜 픽업지점.
                val oName = reverseGeocode(lat, lng) ?: ""
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                // 배지 출발동도 픽업 기준으로 교정
                prefs.edit().putString("auto_origin_dong", oName).apply()
                val userId = prefs.getString("user_id", null)
                val json = JSONObject().apply {
                    put("user_id", userId)
                    if (oName.isNotBlank()) put("origin", oName)
                    put("origin_lat", lat); put("origin_lng", lng)
                    /* ★ [2026-11-30] 콜 수락 위치 — 여태 여기서 덮어쓰고 버린 값이다.
                     *  이게 있어야 "몇 km 에서 콜이 떴나"를 셀 수 있다. */
                    if (callLat != 0.0 || callLng != 0.0) { put("call_lat", callLat); put("call_lng", callLng) }
                    /* 픽업 거리: 우버가 화면에 띄운 값이 있으면 그걸 쓰고(screen),
                     *  없으면 콜 수락 지점 → 픽업 지점 직선거리로 계산한다(gps).
                     *  직선거리는 실제 주행보다 짧다 — 출처를 같이 남겨 나중에 섞어 쓰지 않게 한다. */
                    if (pickupKmMax >= 0 && pickupTripId == tripId) {
                        put("pickup_km", pickupKmMax)
                        if (pickupMinMax >= 0) put("pickup_min", pickupMinMax)
                        put("pickup_src", "screen")
                    } else if (callLat != 0.0 || callLng != 0.0) {
                        put("pickup_km", Math.round(distanceMeters(callLat, callLng, lat, lng) / 10.0) / 100.0)
                        put("pickup_src", "gps")
                    }
                    // [실차시간 2단계] 탑승 시각 기록 → 실차 = 탑승~하차
                    put("boarded_at", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date()))
                }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 15000; readTimeout = 15000
                }
                conn.outputStream.write(json.toString().toByteArray())
                conn.responseCode
                Log.d(TAG, "📍 출발지 픽업지점으로 재설정: #$tripId -> $oName")
                sendDebugLog("BOARDING", "#$tripId | 탑승 픽업 $oName")
                conn.disconnect()
            } catch (e: Exception) { Log.e(TAG, "출발지 재설정 실패: ${e.message}") }
        }.start()
    }

    /**
     * [v93] 콜이 잡혔는데 좌표가 없거나 낡았을 때 — 위치를 깨운다.
     *
     * v92까지는 자동기록이 켜져 있으면 근무와 무관하게 24시간 GPS를 켜뒀다. 그래서 좌표가 늘 있었지만,
     * 퇴근한 뒤에도 비번날에도 계속 위치를 봤다. 위치기반서비스사업 신고서에는
     * "근무(운행) 상태인 동안에 한함"으로 신고해놓고 실제로는 그렇지 않았다.
     *
     * 이제 미출근이면 LocationTrackingService가 스스로 내려간다. 대신 콜이 잡히는 바로 그 순간
     * 여기서 다시 깨우고, 상시 추적을 기다리지 않도록 1회성 위치를 별도로 한 방 받아둔다.
     * 서비스가 첫 좌표를 주기까지 몇 초 걸리는데 그 사이 콜을 놓치면 안 되기 때문이다.
     *
     * 좌표를 못 받으면 호출부의 '좌표없음/스테일 → return' 방어에 걸려 트립이 안 만들어진다.
     * 그게 맞다 — 출발지 없는 유령 트립을 만드는 것보다 낫다.
     */
    private fun wakeLocationForCall() {
        try { startForegroundService(Intent(this, LocationTrackingService::class.java)) } catch (e: Exception) {}
        try {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.ACCESS_FINE_LOCATION
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val fused = com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(this)
            fused.getCurrentLocation(
                com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, null
            ).addOnSuccessListener { loc ->
                if (loc != null) {
                    LocationTrackingService.currentLat = loc.latitude
                    LocationTrackingService.currentLng = loc.longitude
                    LocationTrackingService.lastLocationTime = System.currentTimeMillis()
                    Log.d(TAG, "📍 콜 감지 → 즉시 위치 취득: ${loc.latitude}, ${loc.longitude}")
                }
            }
        } catch (e: Exception) { Log.e(TAG, "즉시 위치 실패: ${e.message}") }
    }

    // [근무 자동출근] 자동기록으로만 운행하는 기사는 '출근'이 안 눌려 근무세션이 방치됨(시간·시급·궤적 어긋남).
    //   → 자동기록 트립이 생기면 근무세션을 자동 시작/재개하고, 무한누적 방지로 자동마감 기본값(15h)을 건다.
    private fun ensureWorkStarted() {
        try {
            val p = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val ws = p.getLong("work_start", 0L)
            val ps = p.getLong("work_pause_start", 0L)
            var pushWs = ws; var pushPt = p.getLong("work_paused_total", 0L); var pushPs = ps
            when {
                ws == 0L -> {  // 미출근 → 자동 출근
                    pushWs = now; pushPt = 0L; pushPs = 0L
                    p.edit().putLong("work_start", now).putLong("work_paused_total", 0L).putLong("work_pause_start", 0L)
                        .putInt("work_start_fare", p.getInt("work_day_start_fare", 0))
                        /* ★ [거리게이트 선행조건] 자동출근은 지금까지 meter_local 을 안 넣었다.
                         *  WorkSessionService 가 '근무 중일 때만 누적'으로 바뀌면서(2026-10-05)
                         *  이 값이 없으면 자동기록만 쓰는 기사의 거리가 통째로 0이 된다.
                         *  자동출근을 띄운 폰이 곧 미터 소유자다. */
                        .putBoolean("meter_local", true).apply()
                    // [자동마감 기본값] 미설정일 때만. 기사가 '꺼짐'을 고른 것(work_max_hours_set)은 뒤집지 않는다.
                    if (!p.getBoolean("work_max_hours_set", false) && p.getInt("work_max_hours", 0) == 0)
                        p.edit().putInt("work_max_hours", 15).apply()
                    // [자동마감 직후 재출근 추적] 마감이 '구간 분할' 로 동작하는 것을 집계가 알 수 있게.
                    try { com.callradar.app.WorkAutoEnd.noteChainedAutoStart(this, now) } catch (e: Exception) {}
                    try { com.callradar.app.WorkSegments.open(this, now) } catch (e: Exception) {}   // [v93] 자동출근도 구간을 남긴다
                    /* [2026-11-29] 운행이 시작되면 플로팅을 띄운다(설정이 켜져 있을 때만).
                     *  대표 지적대로 '출근 눌렀을 때'와 '콜이 잡혔을 때' 둘 다에서 뜬다. */
                    try { com.callradar.app.FloatingTripService.showIfWanted(this, "운행 시작") } catch (e: Exception) {}
                }
                // [v93] ps > 0L(일시정지 → 자동 재개) 분기 삭제.
                //  자동기록은 오탐이 난다(플랫폼 대기화면 스침, 즉시취소 콜 등). 트립이 '생겼다'는 것만으로
                //  기사가 눌러둔 일시정지를 풀면 안 된다 — 2026-08-25에 이걸로 3시간 50분이 오계상됐다.
                //  운행이 완료 마감될 때(finalizeCurrentTrip) WorkResume.resumeIfPaused()가 푼다.
                //  다만 궤적은 끊기면 안 되므로, 일시정지 중이어도 아래에서 WorkSessionService는 띄운다.
                ps > 0L -> {
                    try { startForegroundService(Intent(this, WorkSessionService::class.java)) } catch (e: Exception) {}
                    return
                }
                else -> return  // 이미 근무중
            }
            try { startForegroundService(Intent(this, WorkSessionService::class.java)) } catch (e: Exception) {}
            // [일시정지 반영] 쉰 시간은 근무가 아니다 — pushPt 를 넘겨 그만큼 마감을 뒤로 민다.
            try { com.callradar.app.WorkAutoEnd.schedule(this, pushWs, p.getInt("work_max_hours", 15), pushPt) } catch (e: Exception) {}
            val userId = p.getString("user_id", null) ?: return
            val sf = p.getInt("work_start_fare", 0)
            val fWs = pushWs; val fPt = pushPt; val fPs = pushPs
            Thread {
                try {
                    val json = JSONObject().apply { put("user_id", userId); put("work_start", fWs); put("paused_total", fPt); put("pause_start", fPs); put("start_fare", sf) }
                    val conn = (URL("$SERVER_URL/api/work-session").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                        requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 15000; readTimeout = 20000
                    }
                    conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                    conn.responseCode; conn.disconnect()
                    Log.d(TAG, "🟢 자동 출근(근무세션 시작/재개) 서버 반영")
                } catch (e: Exception) { Log.e(TAG, "자동출근 서버반영 실패: ${e.message}") }
            }.start()
        } catch (e: Exception) { Log.e(TAG, "자동출근 실패: ${e.message}") }
    }

    // 결제화면에서 통행료 금액만 뽑는다.
    //  플랫폼마다 표기가 달라서 변형을 함께 받는다: 통행 요금 / 통행료 / 유료도로 / 하이패스
    //  라벨과 숫자 사이에 조사·서술어가 낄 수 있어(예: "통행료는 3,300원") 12자까지 건너뛴다.
    //  단 그 사이에 다른 숫자가 있으면 안 잡는다(미터요금 오독 방지).
    /* ★★ [2026-11-28] **줄바꿈을 허용한다.** 이 정규식은 여태 사실상 안 걸렸다.
     *  옛 패턴은 라벨과 금액 사이에 [^0-9₩\n] 만 허용했다 — 즉 **같은 줄**이어야 했다.
     *  그런데 실제 화면은 전부 줄이 나뉘어 있다(접근성은 뷰 단위로 읽으므로 당연하다):
     *    우버   "입력하신 요금이 맞습니까? / 4,800원 / 미터기 요금 / 4,800원 / 통행 요금 / 0원"
     *    카카오 "손님이 직접결제 하셨나요? / 미터기 요금 / 8,500 / 통행 요금 / 0 / 영수증 발급"
     *  (슬래시가 줄바꿈이다.) 그래서 통행료는 라벨이 버젓이 떠 있어도 0 으로 남았다.
     *  11/28 공항 세 건이 전부 통행료 0 이었던 것도 이 때문으로 보인다.
     *
     *  금액 0 도 잡는다({1,9}). "라벨을 못 봤다"와 "0 이라고 적혀 있다"는 다른 사실이고,
     *  뒤쪽이면 묻지도 알리지도 않아야 하기 때문이다. */
    /* ★★ [2026-12-02] **우버가 라벨 문구를 바꿨다 — 그래서 TOLL 로그가 0건이었다.**
     *
     *  대표가 '미터 요금만 입력' 화면을 캡처해 보내줬다(11/27 녹화). 실제 문구는 이렇다:
     *    "통행료 및 기타 부과 비용 / +₩3,200 / 1개 항목이 최종 금액에 자동으로 추가됩니다"
     *
     *  옛 패턴은 라벨 뒤에 [\s:·] 만 6자까지 허용했다. '및 기타 부과 비용'은 공백이 아닌
     *  한글이라 **라벨이 버젓이 떠 있어도 매칭이 끊겼다.** 금액 앞 '+' 도 허용하지 않았다.
     *  12/02 전표 대조의 차액(#84482 8,400 / #84545 4,100 / #84284 3,200)이 전부 이것이다.
     *
     *  전표 금액 = 미터 요금 + 통행료인데 앱은 미터만 잡았으니 공항 운행마다 꼭 그만큼 비었다. */
    private val TOLL_LABELS = Regex("(?:통행\\s*요금|통행료|유료\\s*도로(?:\\s*이용료)?|하이패스)(?:\\s*및\\s*기타\\s*부과\\s*비용)?[\\s:·]{0,6}\\+?\\s*₩?\\s*([0-9,]{1,9})")

    // 우버 실제 화면(2026-08 확인): 통행료가 없으면 "해당 경로에는 통행료가 발생하지 않았습니다"라고 뜬다.
    //  라벨이 있다고 금액이 있는 게 아니므로, 부정문이면 먼저 걸러낸다.
    private val TOLL_NONE = Regex("통행료가?\\s*(?:발생하지\\s*않|없|미발생)")

    private fun extractToll(allText: String): Int {
        if (TOLL_NONE.containsMatchIn(allText)) return 0
        val m = TOLL_LABELS.find(allText) ?: return 0
        val v = m.groupValues[1].replace(",", "").toIntOrNull() ?: 0
        // 100원 미만은 오독, 10만원 초과는 미터요금을 잘못 물었을 가능성
        return if (v in 100..100000) v else 0
    }

    /* 화면이 **통행료 0 이라고 말했는가.** '못 봤다'와 다르다.
     *  0 이라고 적혀 있으면 묻지도 알리지도 않는다 — 기사를 두 번 귀찮게 하지 않는다.
     *   · 우버  "해당 경로에는 통행료가 발생하지 않았습니다"
     *   · 우버·카카오 "통행 요금 / 0" 또는 "통행 요금 / 0원" */
    private fun tollSaidZero(allText: String, pkg: String?): Boolean {
        /* ★ 우버의 "통행 요금 0" 은 **기사가 채워 넣는 빈 칸**이지 "없다"는 말이 아니다.
         *  실측 11/27 #79929: 화면은 통행 요금 0 이었지만 전표는 13,200원이었다.
         *  그 칸을 믿고 넘기면 오늘 찾아낸 누락을 내일 다시 놓친다.
         *  우버에서 0 을 확정하는 문장은 하나뿐이다 —
         *    "해당 경로에는 통행료가 발생하지 않았습니다"  (우버가 스스로 판단해 적는다)
         *
         *  카카오는 다르다. 그 화면의 '통행 요금' 은 **미터기가 집계한 값**이고,
         *  결제 요청 직전 확인 화면이라 그 숫자가 곧 청구액이다. 0 이면 0 이다. */
        if (TOLL_NONE.containsMatchIn(allText)) return true
        if (pkg == UBER) return false
        val m = TOLL_LABELS.find(allText) ?: return false
        return (m.groupValues[1].replace(",", "").toIntOrNull() ?: -1) == 0
    }

    /**
     * 화면에서 읽은 통행료를 그 운행 기록에 붙인다.
     *
     * [v91] 예전에는 expenses에 지출로 직접 넣었는데, 오늘 기록 수정창에 수동 입력칸이
     *  생기면서 같은 통행료가 두 경로로 들어가 두 번 잡힐 수 있게 됐다.
     *  이제 trips.toll 하나만 원천으로 쓰고, 지출 장부 반영은 서버가 대신 한다
     *  (client_uuid로 트립당 1건 유지).
     */
    private fun putTripToll(tripId: Int, amount: Int) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply {
                    put("user_id", userId); put("toll", amount); put("toll_src", "screen")
                }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 15000; readTimeout = 20000
                }
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode; conn.disconnect()
                Log.d(TAG, "🛣️ 통행료 기록: #$tripId ${amount}원")
            } catch (e: Exception) { Log.e(TAG, "통행료 기록 실패: ${e.message}") }
        }.start()
    }

    /* [호출료] 우버 호출료는 **손님이 더 낸 돈 = 수입**이다. 통행료(경비)와 섞으면 순수익이 틀어진다.
     *  fare 와 따로 보낸다 — 서버 매출이 fare+promo 라서 한쪽에 합쳐 넣으면 이중 계상된다. */
    private fun putTripPromo(tripId: Int, amount: Int) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply {
                    put("user_id", userId); put("promo", amount); put("promo_type", "호출료")
                }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 15000; readTimeout = 20000
                }
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode; conn.disconnect()
                Log.d(TAG, "🛣️ 호출료 기록: #$tripId ${amount}원")
            } catch (e: Exception) { Log.e(TAG, "호출료 기록 실패: ${e.message}") }
        }.start()
    }

    /* [호출료 대기] 금액은 모른다 — **붙는다는 사실만** 남긴다. promo 는 0 그대로 둔다.
     *  promo_type='호출료대기' 가 "퇴근할 때 물어볼 것" 표시다. 금액이 채워지면 '호출료'로 바뀐다.
     *  그래서 매출은 지금 1원도 움직이지 않는다 — 기사가 넣기 전까지 전표와 어긋날 일이 없다. */
    private fun putTripPromoPending(tripId: Int) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply { put("user_id", userId); put("promo_type", "호출료대기") }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 15000; readTimeout = 20000
                }
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode; conn.disconnect()
                Log.d(TAG, "🚨 호출료 대기 표시: #$tripId")
            } catch (e: Exception) { Log.e(TAG, "호출료 대기 표시 실패: ${e.message}") }
        }.start()
    }

    /* [통행료 대기] 호출료 대기와 같은 방식이다. toll 은 0 그대로 두고 toll_src 에만 표시를 남긴다.
     *  금액이 채워지면 toll_src 가 '수동'·'전표대조' 등으로 바뀌면서 대기 목록에서 빠진다.
     *  통행료는 수입이 아니라 경비다 — 매출에 더해지는 게 아니라 순수익에서 차감된다. */
    private fun putTripTollPending(tripId: Int) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply { put("user_id", userId); put("toll", 0); put("toll_src", "통행료대기") }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 15000; readTimeout = 20000
                }
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode; conn.disconnect()
                Log.d(TAG, "\uD83D\uDEE3\uFE0F 통행료 대기 표시: #$tripId")
            } catch (e: Exception) { Log.e(TAG, "통행료 대기 표시 실패: ${e.message}") }
        }.start()
    }

    /* [콜카드] 못 잡은 콜을 **동 단위로만** 센다. 개별 콜은 어디에도 안 남는다.
     *  같은 카드가 1초에도 여러 번 다시 그려지므로 (출발,도착) 키로 2분간 중복을 막는다. */
    @Volatile private var lastCardKey = ""
    @Volatile private var lastCardAt = 0L

    private fun collectCallCard(pkg: String, lines: List<String>) {
        // 동/읍/면/리 토큰만 뽑는다. 건물·문·동호수는 여기서 떨어진다.
        val re = Regex("([가-힣]{1,8}\\d{0,2}(?:동|읍|면|리))")
        val cells = ArrayList<String>(2)
        for (l in lines) {
            val m = re.find(l.trim()) ?: continue
            val v = m.groupValues[1]
            if (cells.isEmpty() || cells[0] != v) { if (!cells.contains(v)) cells.add(v) }
            if (cells.size >= 2) break
        }
        if (cells.size < 2) return                 // 애매하면 안 센다
        val from = cells[0]; val to = cells[1]
        val now = System.currentTimeMillis()
        val key = "$from>$to"
        if (key == lastCardKey && now - lastCardAt < 120_000L) return
        lastCardKey = key; lastCardAt = now
        val plat = PLATFORM_NAMES[pkg] ?: "기타"
        sendDebugLog("CALLCARD", "$plat | $from → $to")
        Thread {
            try {
                val json = JSONObject().apply { put("platform", plat); put("from", from); put("to", to) }
                val conn = (URL("$SERVER_URL/api/callcard").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    doOutput = true; connectTimeout = 8000; readTimeout = 10000
                }
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode; conn.disconnect()
            } catch (e: Exception) {}
        }.start()
    }

    /* [호출료 대기] 상태바에 **조용히** 한 줄 남긴다 — 소리·진동 없음(IMPORTANCE_LOW).
     *  이유: 이어타기 중이면 다음 손님이 이미 타 있다. 운전 중에 울리는 알림은 기사가 끈다.
     *  끈 알림은 없는 알림이다. 그래서 눌러도 되고 안 눌러도 되게 둔다 —
     *  안 누르면 퇴근할 때 어차피 한 번에 묻는다("나중에 입력하기" 버튼이 따로 필요 없다). */
    private fun notifyCallFeePending() {
        try {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(android.app.NotificationChannel(
                "callradar_callfee", "호출료 입력 대기",
                android.app.NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            val txt = "호출료 콜이 있었어요. 금액은 우버가 나중에 얹으니, 퇴근할 때 한 번에 넣으시면 됩니다."
            val n = android.app.Notification.Builder(this, "callradar_callfee")
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setContentTitle("\uD83D\uDE95 호출료 입력 대기")
                .setContentText(txt).setStyle(android.app.Notification.BigTextStyle().bigText(txt))
                .setOnlyAlertOnce(true).setAutoCancel(true).build()
            nm.notify(7971, n)
        } catch (e: Exception) {}
    }

    // [#4116] 마감된 트립의 요금을 서버에서 갱신(수정결제 최종금액 반영).
    /** 이어타기 새 운행 — 시작·탑승 시각을 추정값(앞 손님 요금 입력 시각)으로 고친다. */
    private fun putCarryTimes(tripId: Int, startMs: Long) {
        Thread {
            try {
                val userId = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", null) ?: return@Thread
                val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(startMs))
                val json = JSONObject().apply { put("user_id", userId); put("started_at", iso); put("boarded_at", iso) }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 15000; readTimeout = 15000
                }
                conn.outputStream.write(json.toString().toByteArray()); conn.responseCode; conn.disconnect()
            } catch (e: Exception) { Log.e(TAG, "이어타기 시각 보정 실패: ${e.message}") }
        }.start()
    }

    private fun updateTripFare(tripId: Int, fare: Int) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply { put("user_id", userId); put("fare", fare) }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 15000; readTimeout = 15000
                }
                conn.outputStream.write(json.toString().toByteArray())
                conn.responseCode
                Log.d(TAG, "💱 트립 요금 갱신 완료: #$tripId -> ${fare}원")
                conn.disconnect()
            } catch (e: Exception) { Log.e(TAG, "요금 갱신 실패: ${e.message}") }
        }.start()
    }

    // [자동기록 배지] 트립 종료/취소 시 배지용 동 prefs 정리 → 플로팅이 '시작'으로 복귀.
    private fun clearAutoBadgePrefs() {
        try { getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit().remove("auto_origin_dong").remove("auto_cur_dong").apply() } catch (e: Exception) {}
    }

    // ── [유저제보 103-2] 운행 중 앱 업데이트/강제종료 → 기록이 둘로 갈라진다 ──────────
    //  "자동 운행 중 업데이트 하니 기록이 분산된다. 앱이 스스로 재시작은 했으나
    //   출발지가 다시 시작한 지점부터다"
    //
    //  원인: 트립 상태(lastTripId·출발좌표·탑승여부)가 **메모리에만** 있었다.
    //   앱을 업데이트하면 프로세스가 죽고 전부 -1 로 초기화된다.
    //   그 뒤 택시앱 화면이 다시 뜨면 '새 콜'로 보고 트립을 새로 만든다.
    //   → 한 운행이 두 건으로 갈리고, 새 건의 출발지는 재시작한 지점(=도중)이 된다.
    //   운행 중 업데이트는 흔한 일이라 이건 반드시 살아남아야 하는 상태다.
    //
    //  해결: 트립을 만들 때·손님 태울 때 디스크에 적어두고, 서비스가 다시 붙으면 이어받는다.
    //   좌표는 Float 로 저장하면 소수점이 잘려 출발지가 수십 미터 틀어지므로 문자열로 둔다.
    private fun saveTripState() {
        try {
            getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit()
                .putInt("auto_trip_id", lastTripId)
                .putString("auto_trip_platform", tripPlatform)
                .putLong("auto_trip_started", tripStartedAt)
                .putString("auto_trip_olat", originLat.toString())
                .putString("auto_trip_olng", originLng.toString())
                .putBoolean("auto_trip_boarded", passengerBoarded)
                .putInt("auto_trip_fare", lastDetectedFare)
                .apply()
        } catch (e: Exception) {}
    }

    private fun clearTripState() {
        try {
            getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit()
                .remove("auto_trip_id").remove("auto_trip_platform").remove("auto_trip_started")
                .remove("auto_trip_olat").remove("auto_trip_olng")
                .remove("auto_trip_boarded").remove("auto_trip_fare").apply()
        } catch (e: Exception) {}
    }

    /** 서비스가 다시 붙었을 때 진행 중이던 운행을 이어받는다. 이어받을 게 없으면 아무것도 안 한다. */
    private fun restoreTripState() {
        try {
            val p = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val tid = p.getInt("auto_trip_id", -1)
            val startedAt = p.getLong("auto_trip_started", 0L)
            if (tid <= 0 || startedAt <= 0L) return
            // 6시간(MAX_TRIP_DURATION)이 지난 건 이어받지 않는다 — 어제 것이 되살아나면 더 나쁘다.
            if (System.currentTimeMillis() - startedAt > MAX_TRIP_DURATION) { clearTripState(); return }
            lastTripId = tid
            activeTripId = tid
            activeTripStartedAt = startedAt
            tripStartedAt = startedAt
            tripPlatform = p.getString("auto_trip_platform", "") ?: ""
            if (tripPlatform.isNotEmpty()) { lastPlatform = tripPlatform; lastTaxiPlatform = tripPlatform }
            originLat = p.getString("auto_trip_olat", "0")?.toDoubleOrNull() ?: 0.0
            originLng = p.getString("auto_trip_olng", "0")?.toDoubleOrNull() ?: 0.0
            passengerBoarded = p.getBoolean("auto_trip_boarded", false)
            if (passengerBoarded) autoBoarded = true
            lastDetectedFare = p.getInt("auto_trip_fare", 0)
            val mins = (System.currentTimeMillis() - startedAt) / 60000
            Log.d(TAG, "♻️ 트립 이어받음: #$tid | $tripPlatform | ${mins}분 경과")
            sendDebugLog("TRIP_RESTORE", "#$tid | $tripPlatform | ${mins}분 경과 | 탑승=$passengerBoarded")
        } catch (e: Exception) { Log.e(TAG, "트립 복원 실패: ${e.message}") }
    }

    // [v53 #124] 플로팅 배지에서 기사가 직접 거는 수동 취소 — 가맹 자동취소 놓침·유령콜 안전망.
    fun cancelActiveTripManually() {
        if (lastTripId <= 0) return
        sendDebugLog("CANCEL_MANUAL", "#$lastTripId | $lastPlatform | 배지 수동취소")
        deleteCurrentTrip()
    }

    // [완료콜누락 방어] 배지 '완료?' 탭 → 현재 진행중 트립을 정상 완료로 마감(기록 유지 · 삭제 아님).
    //  다른 앱 쓰다 '운행 완료' 접근성 클릭을 놓쳐 activeTripId가 안 풀린 케이스를 기사가 원터치로 복구.
    //  캐시된 요금(lastDetectedFare)이 있으면 살리고, 없으면 0원 마감(기록 탭에서 수정).
    fun finalizeActiveTripManually() {
        if (lastTripId <= 0) return
        sendDebugLog("FINALIZE_MANUAL", "#$lastTripId | $lastPlatform | 배지 수동완료 ${lastDetectedFare}원")
        finalizeCurrentTrip(if (lastDetectedFare > 0) lastDetectedFare else 0)
    }

    // [완료콜누락 예방] 카드결제 알림이 진행중 콜과 매칭될 때(=운행 종료 신호) 호출.
    //  요금을 지정 금액으로 완료 마감 + activeTripId 해제 + 배지 정리. '운행 완료' 접근성 탭을 놓쳐도 결제가 대신 마감.
    fun finalizeActiveTripWithFare(fare: Int): Boolean {
        if (lastTripId <= 0) return false
        sendDebugLog("FINALIZE_PAY", "#$lastTripId | $lastPlatform | 결제로 완료마감 ${fare}원")
        finalizeCurrentTrip(fare)
        return true
    }

    // 취소 시 트립 삭제 (0원 유령기록 방지)
    /* 못 지운 운행을 적어 둔다. 전파가 끊긴 지하차도·터널에서 취소하면 한 번에 실패하는데,
     *  여태 그걸 기억하지 않아 유령이 그대로 남았다. 다음 기회에 다시 지운다. */
    /* 화면이 "통행료 0" 이라고 말한 운행. 마감 시점에는 화면 글자가 없으므로
     *  본 순간에 적어 두고 마감 때 꺼내 쓴다. */
    @Volatile private var tollZeroTripId = -1
    @Volatile private var lastQuestKey = ""
    /** 같은 예약 화면이 여러 번 그려져도 한 번만 남기기 위한 표시. */
    @Volatile private var lastReserveKey = ""
    /** 같은 퀘스트 보상을 거듭 보내지 않기 위한 표시(화면은 몇 번이고 다시 그려진다). */
    /* ★ [2026-12-01 수정] 예전엔 키를 **하나만** 들고 있었다(`lastQuestRewardKey`). 수입 화면
     *   한 장에 퀘스트가 두 건(1,500 / 3,000) 있으면 두 번째가 첫 번째 키를 밀어내서,
     *   화면을 다시 그릴 때 첫 번째가 또 날아갔다. 보낸 것은 전부 기억한다. */
    private val questRewardSent = java.util.Collections.synchronizedSet(HashSet<String>())
    /* ★ 전송은 **한 줄로 세워서** 보낸다. 보상마다 Thread 를 따로 띄우니 두 요청이 같은 초에
     *   서버에 닿아, 둘 다 "이 운행은 promo 가 비었다"고 보고 같은 운행을 골랐다(1,500원 유실). */
    private val questPostExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var lastPayTripId = -1

    /* 결제수단 표시. 'direct' 는 **기사가 직접 받았다**는 뜻이고 현금/카드는 아직 모른다.
     *  전표를 넣으면 섹션으로 확정된다(신용카드 섹션→카드 / 어디에도 없음→현금). */
    private fun putTripPayment(tripId: Int, pay: String) {
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null) ?: return@Thread
                val json = JSONObject().apply { put("user_id", userId); put("payment_type", pay) }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 15000; readTimeout = 20000
                }
                conn.outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode; conn.disconnect()
                Log.d(TAG, "\uD83D\uDCB3 결제수단 기록: #$tripId $pay")
            } catch (e: Exception) { Log.e(TAG, "결제수단 기록 실패: ${e.message}") }
        }.start()
    }

    private fun rememberFailedDelete(tripId: Int) {
        try {
            val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val cur = prefs.getString("pending_deletes", "") ?: ""
            val set = cur.split(",").filter { it.isNotBlank() }.toMutableSet()
            set.add(tripId.toString())
            // 너무 쌓이면 오래된 것부터 버린다 — 이건 안전망이지 장부가 아니다.
            val keep = set.toList().takeLast(20).joinToString(",")
            prefs.edit().putString("pending_deletes", keep).apply()
        } catch (e: Exception) {}
    }

    /* 새 운행이 시작될 때 한 번 재시도한다. 그때는 보통 전파가 돌아와 있다. */
    private fun retryFailedDeletes() {
        try {
            val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val cur = prefs.getString("pending_deletes", "") ?: ""
            if (cur.isBlank()) return
            val userId = prefs.getString("user_id", null) ?: return
            val ids = cur.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }
            if (ids.isEmpty()) { prefs.edit().remove("pending_deletes").apply(); return }
            prefs.edit().remove("pending_deletes").apply()   // 먼저 비운다 — 또 실패하면 다시 쌓인다
            Thread {
                for (tid in ids) {
                    try {
                        val json = JSONObject().apply { put("user_id", userId) }
                        val conn = (URL("$SERVER_URL/api/trips/$tid").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                            requestMethod = "DELETE"; setRequestProperty("Content-Type", "application/json")
                            doOutput = true; connectTimeout = 10000; readTimeout = 10000
                        }
                        conn.outputStream.write(json.toString().toByteArray())
                        val code = conn.responseCode; conn.disconnect()
                        if (code in 200..299) sendDebugLog("TRIP_DELETE_RETRY", "#$tid | 성공")
                        else rememberFailedDelete(tid)
                    } catch (e: Exception) { rememberFailedDelete(tid) }
                }
            }.start()
        } catch (e: Exception) {}
    }

    private fun deleteCurrentTrip() {
        val tripId = lastTripId
        if (tripId <= 0) return
        lastTripId = -1; activeTripId = -1  // [v3.1x] 취소 → 이후 결제알림은 길빵으로
        lastDetectedFare = 0
        stopDestUpdateTimer()
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null)
                val json = JSONObject().apply { put("user_id", userId) }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "DELETE"; setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 10000; readTimeout = 10000
                }
                conn.outputStream.write(json.toString().toByteArray())
                /* ★★ [2026-11-27] 응답을 **읽고 판정한다.**
                 *  여태 responseCode 를 호출만 하고 버렸다. 그래서 서버가 거부해도,
                 *  요청이 아예 안 나가도 로그에는 늘 "삭제"라고 찍혔다.
                 *
                 *  실측(11/27 전수검사): 유령 운행 38 건(기사 15 명). 그 기사들의 로그에
                 *  **TRIP_DELETE_API 가 한 건도 없다** — 서버는 이 로그를 대상이 없어도
                 *  남기므로, 요청 자체가 서버에 닿지 않았다는 뜻이다.
                 *  어디서 끊기는지 모르는 채로는 고칠 수 없으니, 먼저 보이게 만든다.
                 *  (이 로그가 쌓이면 원인이 드러난다 — 예외인지, 거부인지, 타임아웃인지.) */
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) {
                    Log.d(TAG, "🗑️ 취소 트립 삭제: #$tripId")
                } else {
                    Log.e(TAG, "취소 트립 삭제 거부: #$tripId HTTP $code")
                    sendDebugLog("TRIP_DELETE_FAIL", "#$tripId | HTTP $code")
                    rememberFailedDelete(tripId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "트립 삭제 실패: ${e.message}")
                sendDebugLog("TRIP_DELETE_FAIL", "#$tripId | ${e.javaClass.simpleName}: ${e.message}")
                rememberFailedDelete(tripId)
            }
            finally { clearAutoBadgePrefs(); clearTripState(); synchronized(this) { lastTripId = -1; activeTripId = -1; lastLocalTripId = -1; lastSentDest = ""; lastSentTime = 0L; tripStartedAt = 0L; passengerBoarded = false; originLat = 0.0; originLng = 0.0; tripPlatform = ""
                // [취소후 새콜] 취소 직후 이어지는 새 콜이 즉시 감지되게 억제창·잔여상태 완전 초기화.
                clickHandledUntil = 0L; lastTriggerTime = 0L; originRestamped = false; recentFinalTripId = -1; isSendingTrip = false; screenAddrPickup = ""; screenAddrDest = ""; lastLoggedScreenAddr = "" } }
        }.start()
    }

    private fun finalizeCurrentTrip(fare: Int) {
        val tripId = lastTripId
        if (tripId <= 0) return
        /* [2026-11-25] 마지막 운행 시각. '자동기록 끊김' 알림이 **자는 동안** 울리는 걸 막는 데 쓴다.
         *  (아래 reportPreviousOutage 머리말 참고) */
        try { getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            .edit().putLong("last_trip_at", System.currentTimeMillis()).apply() } catch (e: Exception) {}
        // [v93 일시정지 자동해제] 운행이 실제로 완료 마감된 지금에서야 일시정지를 푼다.
        //  트립 생성(ensureWorkStarted) 시점이 아니다 — 거기선 오탐·즉시취소 콜도 통과해버렸다.
        //  취소된 트립은 deleteCurrentTrip으로 빠지므로 여기 오지 않는다.
        try { com.callradar.app.WorkResume.resumeIfPaused(this, "자동기록 운행 완료") } catch (e: Exception) {}
        var actualFare = if (fare > 0) fare else lastDetectedFare   // [거리방어] FARE_SUSPECT_ZERO 에서 비울 수 있다
        // [#4116] 마감 직후 '입력하신 요금이 맞습니까? Y'로 기사가 수정결제하면 Y로 갱신하기 위해 잠깐 기억.
        recentFinalTripId = tripId; recentFinalFare = actualFare; recentFinalAt = System.currentTimeMillis(); recentFinalPlat = tripPlatform
        // [v3.1x5] 끝난 자리·시각 기억 — 같은 자리에서 바로 또 생기는 2중 기록을 막는 근거.
        lastEndAt = System.currentTimeMillis()
        lastEndLat = LocationTrackingService.currentLat
        lastEndLng = LocationTrackingService.currentLng
        lastTripId = -1; activeTripId = -1  // [v3.1x] 정상 종료
        lastAutoEndAt = System.currentTimeMillis()
        lastDetectedFare = 0
        stopDestUpdateTimer()
        val lat = LocationTrackingService.currentLat
        val lng = LocationTrackingService.currentLng
        /* [#679 저요금 방어] 장거리(15km+)인데 요금이 비상식(km당 500원 미만)이면 오기록 의심.
         *
         *  ★★ [2026-11-16] 여태 **저장은 그대로 하고 알림만** 띄웠다. 그게 더 나쁘다는 게 드러났다.
         *   실측 #71033: 32.6km 운행이 4,200원으로 저장됐다. 대표가 알림을 보고 고쳤는데
         *   **41,200원으로 고쳤고 실제는 46,300원이었다.** 앱이 보여준 틀린 숫자가 기준점이 돼서
         *   고치는 값까지 그 언저리로 끌어당겼다. 전표를 뽑기 전엔 아무도 못 잡는다.
         *   원인은 대표가 짚었다 — "우버 금액 입력하다가 콜이 떠서 중간에 끊겼다."
         *   치다 만 숫자다.
         *
         *   그래서 **틀린 숫자 대신 빈 칸을 남긴다.** 빈 칸은 홈에 '금액 미반영'으로 뜨고
         *   기사가 전표나 우버 영수증을 보고 채운다. 틀린 숫자는 그 기회조차 뺏는다.
         *   모르면 모른다고 두는 게 맞다 — 이 앱의 숫자는 사납금 정산에 쓰인다. */
        try {
            if (actualFare > 0 && originLat != 0.0 && lat != 0.0) {
                val distKm = distanceMeters(originLat, originLng, lat, lng) / 1000.0
                if (distKm >= 15.0 && actualFare < distKm * 500) {
                    val wrong = actualFare
                    sendDebugLog("FARE_SUSPECT_ZERO", "#$tripId | ${wrong}원 | ${String.format("%.1f", distKm)}km → 비움")
                    actualFare = 0
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                        nm.createNotificationChannel(android.app.NotificationChannel("callradar_farecheck", "요금 확인", android.app.NotificationManager.IMPORTANCE_HIGH))
                        val txt = "${String.format("%.0f", distKm)}km 운행인데 ${String.format("%,d", wrong)}원으로 읽혔어요. 치다 만 숫자 같아 비워뒀습니다 — 기록에서 실제 요금을 넣어주세요."
                        val n = android.app.Notification.Builder(this, "callradar_farecheck")
                            .setSmallIcon(android.R.drawable.ic_dialog_alert)
                            .setContentTitle("⚠️ 요금 확인 필요")
                            .setContentText(txt).setStyle(android.app.Notification.BigTextStyle().bigText(txt))
                            .setAutoCancel(true).build()
                        nm.notify(7900, n)
                    }
                }
            }
        } catch (e: Exception) {}
        /* ★★ [2026-11-22 철회] 100원 단위로 **맞추던 것**을 뺀다. 읽은 값 그대로 둔다.
         *
         *  11/19 에 넣었다. 근거는 "한국 택시 요금은 100원 단위"였고, 실측 #73246 이
         *  15,288원으로 저장됐는데 전표가 15,300원이어서 맞는 보정처럼 보였다.
         *
         *  대표 지적(11/22): "10원 단위 기록하게 해. 100원 단위니까 문제가 생긴다고 해."
         *  미터기 요금은 100원 단위라도 기사 손에 들어오는 금액은 아니다 —
         *  플랫폼 수수료·할인·보너스가 붙으면 10원 자리가 살아 있다.
         *
         *  그리고 방향이 틀렸다. 앱이 금액을 **고쳐 쓰면** 기사는 틀린 줄도 모른다.
         *  11/17 정관 그대로다 — "틀린 숫자 대신 빈 칸을 남긴다. 모르면 모른다고 두는 게 맞다.
         *  이 앱의 숫자는 사납금 정산에 쓰인다."
         *  대표 재지시: "미터기 금액 그대로, 원 단위만 절삭하고 10원 단위는 기록되게."
         *  그래서 **1원 자리만 버린다.** 10원 자리는 살린다(15,288 → 15,280).
         *  올림이 아니라 버림이다 — 모르는 돈을 만들어 내지 않는다. */
        try {
            if (actualFare > 0 && actualFare % 10 != 0) {
                val cut = (actualFare / 10) * 10       // 올리지 않는다 — 버린다
                sendDebugLog("FARE_ODD", "#$tripId | ${actualFare}원 → ${cut}원 (원 단위 절삭)")
                actualFare = cut
            }
        } catch (e: Exception) {}

        /* ★★ [2026-11-19] 인천공항행인데 통행료가 0이면 빠진 것이다.
         *  실측 #73131(11/19) 59,000원 저장 / 전표 62,200원, #71xxx(11/17)도 같은 3,200원 차이.
         *  우버는 통행료를 '미터 요금만 입력' 화면에만 띄우고 그 화면을 놓치면 조용히 0이 된다.
         *
         *  ★ [같은 날 정정] 대표 지적 — "운서동에서 공항 표를 잡으면 통행료가 없다.
         *   이미 통행료 구간을 다 지났기 때문에."  맞다. 통행료는 공항이 받는 게 아니라
         *   **다리가** 받는다(인천대교·영종대교). 영종도 안에서 탄 손님은 다리를 안 건넌다.
         *   공항 대기줄에서 받는 짧은 콜이 여기 해당한다 — 하루에도 여러 번이다.
         *   목적지만 보고 경고하면 그 전부가 오탐이 되고, 오탐이 쌓이면 진짜 누락 때도 안 보게 된다.
         *
         *   그래서 **다리를 건넜을 때만** 묻는다:
         *    ① 출발이 영종도 밖이고   ② 직선거리 15km 이상.
         *   김포공항은 아예 뺀다 — 서울 안이고 통행료 없이 가는 게 정상이다. */
        try {
            val toIcn   = lat in 37.42..37.50 && lng in 126.42..126.50     // 인천공항 T1·T2
            val fromYj  = originLat in 37.42..37.57 && originLng in 126.34..126.62  // 영종도·공항 일대
            /* ★★ [2026-11-27] **귀로도 본다.** 통행료를 받는 건 공항이 아니라 다리다.
             *  여태 조건이 toIcn(도착이 공항) 한 방향뿐이었다. 11/19 에 "영종도에서 탄 손님은
             *  다리를 안 건넌다"는 대표 지적을 반영하면서 방향을 한쪽으로 잠갔고,
             *  그 바람에 **공항에서 나오는 길은 통째로 감지 밖**이 됐다.
             *  실측 11/27 #79969(공항→한남동): 통행료 12,200원이 로그 한 줄 없이 사라졌다.
             *  같은 날 #79929(서울→공항)는 경고라도 떴는데 이쪽은 그조차 없었다.
             *  조건은 대칭이다 — 영종도 밖 ↔ 공항 사이를 15km 넘게 오갔으면 다리를 건넌 것이다. */
            val fromIcn = originLat in 37.42..37.50 && originLng in 126.42..126.50
            val toYj    = lat in 37.42..37.57 && lng in 126.34..126.62
            val crossedBridge = (toIcn && !fromYj) || (fromIcn && !toYj)
            /* ★★ [2026-11-27 대표 지적] "공항 갈 때 다리만 넘는 게 아니라 고속도로 톨게이트를
             *  중간중간 지나잖아. 막히면 돌아가고, 올림픽이나 강변북로를 안 타면 통행료가 올라가."
             *
             *  맞다. 그러면 '공항을 오갔나'는 **처음부터 틀린 축**이었다. 통행료는 다리가 아니라
             *  유료도로가 받는다. 서울 밖 장거리면 어디든 붙을 수 있다(10월 곤지암·부발·홍성도
             *  같은 구멍이었을 것이다). 그래서 공항 밖까지 넓힌다.
             *
             *  넓히면 오탐이 는다 — 국도로만 가면 통행료가 0이다. 11/19 에 "오탐이 쌓이면
             *  진짜 누락 때도 안 보게 된다"고 정리한 그 함정이다. 그래서 팝업에 [통행료 없음]을
             *  같이 둔다(서버 toll-skip). 오탐 비용이 버튼 한 번이면 넓혀도 된다.
             *
             *  ★ 다음 단계는 **톨게이트 좌표**다(대표 제안). 궤적이 영업소 반경을 지났는지 보면
             *    추측 없이 '유료도로를 탔다'가 확정된다. 그때 이 거리 규칙은 걷어낸다. */
            val seoulBox = { la: Double, ln: Double -> la in 37.42..37.71 && ln in 126.76..127.19 }
            val outOfSeoul = (originLat != 0.0 && lat != 0.0) &&
                             (!seoulBox(lat, lng) || !seoulBox(originLat, originLng))
            val longTrip = originLat != 0.0 && lat != 0.0 &&
                           distanceMeters(originLat, originLng, lat, lng) >= 20000.0
            val farEnough = originLat != 0.0 && lat != 0.0 &&
                            distanceMeters(originLat, originLng, lat, lng) >= 15000.0
            /* ★★ [2026-11-27] 화면에서 본 통행료를 **마감할 때도** 쓴다.
             *  여태 통행료를 쓰는 길이 둘뿐이었다 — 요금 화면 스캔, 그리고 종료 화면 스캔.
             *  오늘처럼 둘 다 안 돌고 타이핑만 온 운행에서는 pendingToll 을 들고도 안 썼다.
             *  마감은 어떤 경로로 끝나든 반드시 지나간다. 여기서 한 번 더 막는다. */
            if (pendingToll > 0 && lastTollTripId != tripId) {
                lastTollTripId = tripId
                sendDebugLog("TOLL_FINALIZE", "#$tripId | ${pendingToll}원 | 마감 시 기록")
                putTripToll(tripId, pendingToll)
            }
            /* ★★ [2026-11-28] **화면이 0 이라고 말했으면 묻지 않는다.**
             *  통행료 라벨을 제대로 읽게 고치고 나니(줄바꿈 허용), 대부분의 운행은 화면이 이미
             *  "통행 요금 0" 또는 "통행료가 발생하지 않았습니다" 라고 말하고 있었다.
             *  그걸 무시하고 거리·좌표로 추측해 묻는 것이 바로 오탐이다. */
            val saidZero = (tollZeroTripId == tripId)
            val tollLikely = !saidZero && ((crossedBridge && farEnough) || (outOfSeoul && longTrip))
            if (tollLikely && pendingToll <= 0 && actualFare > 0) {
                val dir = if (crossedBridge) (if (toIcn) "인천공항행" else "인천공항발") else "서울 밖 장거리"
                sendDebugLog("TOLL_MISS_AIRPORT", "#$tripId | ${actualFare}원 | $dir(다리 건넘)인데 통행료 0")
                /* ★★ [2026-11-27] 알림만 던지고 끝내지 않는다.
                 *  알림은 운행 중에 뜬다 — 운전하는 사람은 못 본다. 실제로 11/27 두 건이
                 *  그렇게 지나갔고(13,200원·12,200원), 밤에 전표를 맞춰보고서야 알았다.
                 *  호출료가 쓰는 길을 그대로 쓴다: 금액은 0 그대로 두고 **대기 표시만** 남겨
                 *  퇴근할 때 묻는다. 매출은 지금 1원도 안 움직인다.
                 *
                 *  ★ 금액을 추측하지 않는다. 대표 실측(11/27): 길이 막혀 우회로를 타면
                 *    통행료가 달라진다 — 같은 공항 운행인데 13,200원과 12,200원이었다.
                 *    '공항이면 6,600원' 같은 고정값을 넣었다면 둘 다 틀렸을 것이다. */
                putTripTollPending(tripId)
                /* ★★ [2026-11-28 대표 지적] "알림이 약간 상황에 맞지 않게 뜬다.
                 *  공항에 갔을 때도 뜨는 알람이 있어."
                 *
                 *  맞다. 실측: 공항을 오갈 때마다 울렸다(11/22~11/28 매일 1~3건).
                 *  틀린 알림은 아니었다 — 11/27 두 건은 실제로 13,200·12,200원이 빠져 있었다.
                 *  문제는 **운전 중에 떠서 아무것도 못 한다**는 것이다. 보고 넘기면 그만이다.
                 *
                 *  게다가 오늘 감지를 '서울 밖 20km' 까지 넓혔다. 알림까지 같이 넓혔다면
                 *  경기도 장거리마다 울렸을 것이다 — 넓혀야 할 건 안전망이지 알림이 아니다.
                 *
                 *  퇴근 팝업이라는 안전망이 생겼으므로 **알림은 띄우지 않는다.**
                 *  대기 표시(putTripTollPending)는 위에서 이미 남겼으니 밤에 한 번에 묻는다. */
            }
        } catch (e: Exception) {}

        val destScr = screenAddrDest   // [v50] 운행 중 마지막으로 긁은 목적지 주소
        Thread {
            try {
                val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
                val userId = prefs.getString("user_id", null)
                val json = JSONObject().apply {
                    put("user_id", userId)
                    if (actualFare > 0) put("fare", actualFare)
                    // [v3.1v] 정상 종료 표시 - 택시투데이 금액 매칭이 유령트립(취소)을 배제하는 근거
                    put("ended_at", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                    }.format(java.util.Date()))
                    // [유저592] 우버 결제수단 — 완료 화면에서 읽은 값(자동결제/직접결제)을 함께 저장.
                    //  예전엔 우버가 결제수단을 안 보내서 전부 기본값(auto)이 됐고, 현금 운행도 자동결제로 찍혔다.
                    uberPayType?.let { pt -> put("payment_type", pt) }
                    // [v57] 자정 날짜귀속: day_start_hour를 설정한 유저면 완료시각 기준 영업일을 business_date로 보냄(서버가 출근일 대신 이 값 사용).
                    //  미설정 유저는 안 보냄 → 기존 '출근일 귀속' 유지(야간기사 회귀 방지).
                    if (prefs.getBoolean("day_start_set", false)) {
                        // ★ [2026-09-10] 영업일 경계는 BusinessDay 가 정한다(앱에 같은 계산이 5벌 있었다).
                        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Seoul"))
                        // ★ apply{} 안이라 this 는 JSONObject 다. 서비스 컨텍스트를 명시한다.
                        cal.timeInMillis = com.callradar.app.BusinessDay.startOf(this@NaviIntentReceiver)
                        put("business_date", String.format("%04d-%02d-%02d", cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH)))
                    }
                    // [v53] 화면주소 파싱 제거 — 완료 순간 GPS(하차점)만. 이동>300m일 때 지오코딩.
                    val hasGps = lat != 0.0 || lng != 0.0
                    val dist = if (hasGps) distanceMeters(originLat, originLng, lat, lng) else 0.0
                    // [v92] 좌표와 이름을 분리해 저장한다.
                    //  예전엔 '이름을 못 얻으면 좌표도 안 보내는' 구조였다:
                    //   ① reverseGeocode는 Geocoder(네트워크 의존)라 지하주차장·터널·음영에서 흔히 null
                    //   ② 이동 300m 이하면 아예 호출도 안 함
                    //  둘 중 하나만 걸려도 서버의 도착지가 출발지 그대로 남아
                    //  '출발=도착' 이상치가 됐다(120일 549건, 그중 513건이 "이름은 있는데 좌표만 같음").
                    //  하차 GPS는 이름과 무관하게 확실한 사실이므로 항상 남긴다.
                    if (hasGps) { put("dest_lat", lat); put("dest_lng", lng) }
                    /* ★★ [2026-11-30] 픽업(공차) 거리 — 마감할 때 같이 보낸다.
                     *  우버는 출발지 재설정(restamp)을 하지 않기로 했으므로(미리받기 회귀 위험),
                     *  그 경로로는 서버에 갈 일이 없다. 마감이 유일한 통로다.
                     *  화면에서 읽은 값이 있을 때만 보낸다 — 없으면 아예 안 보낸다(0 을 지어내지 않는다).
                     *  서버는 COALESCE(기존값, 새값) 이라 한 번 들어오면 덮이지 않는다. */
                    if (pickupKmMax >= 0 && pickupTripId == tripId) {
                        put("pickup_km", pickupKmMax)
                        if (pickupMinMax >= 0) put("pickup_min", pickupMinMax)
                        put("pickup_src", "screen")
                        if (callLat != 0.0 || callLng != 0.0) { put("call_lat", callLat); put("call_lng", callLng) }
                    }
                    val destName = if (hasGps && dist > 300) reverseGeocode(lat, lng) else null
                    if (!destName.isNullOrEmpty()) put("destination", destName)
                }
                val conn = (URL("$SERVER_URL/api/trips/$tripId").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                    requestMethod = "PUT"; setRequestProperty("Content-Type", "application/json")
                    doOutput = true; connectTimeout = 30000; readTimeout = 30000
                }
                conn.outputStream.write(json.toString().toByteArray())
                conn.responseCode
                Log.d(TAG, "✅ 트립 마감: #$tripId (요금: ${actualFare}원)")
                conn.disconnect()
                if (lastLocalTripId > 0) {
                    val destName = reverseGeocode(lat, lng) ?: ""
                    LocalTripDatabase.getInstance(this).updateDestination(lastLocalTripId, destName, lat, lng, fare)
                }
                /* [2026-11-15] 귀로 알림 — 결제가 끝난 지금이 기사가 다음을 정하는 순간이다.
                 *  거점 밖에서 끝났을 때만 뜬다. 조회·표시는 HomewardAlert 가 자기 스레드에서
                 *  하므로 이 마감 경로를 붙잡지 않는다. 결제 화면이 걷히도록 1.5초 기다린다. */
                /* [2026-12-05] 직접결제로 끝나 0원이면 5분 뒤 다시 본다. 카드면 결제 알림이 그 사이 채운다.
                 *  그래도 0원이면 현금으로 보고 한 번 묻는다(CashAsk 머리말). 길빵/예약은 종료 팝업이 따로 묻는다. */
                if (actualFare <= 0 && !tripPlatform.contains("길빵")) {
                    try { com.callradar.app.CashAsk.schedule(this, tripId, tripPlatform.ifBlank { lastTaxiPlatform }) } catch (e: Exception) {}
                }
                if (lat != 0.0 || lng != 0.0) {
                    try {
                        com.callradar.app.HomewardAlert.schedule(
                            this, lat, lng, screenAddrDest.ifBlank { reverseGeocode(lat, lng) ?: "" })
                    } catch (e: Exception) {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "트립 마감 실패: ${e.message}")
            } finally {
                clearAutoBadgePrefs(); clearTripState()
                synchronized(this) {
                    lastTripId = -1; activeTripId = -1; lastLocalTripId = -1
                    lastSentDest = ""; lastSentTime = 0L; tripStartedAt = 0L
                    originLat = 0.0; originLng = 0.0; tripPlatform = ""
                    screenAddrPickup = ""; screenAddrDest = ""; lastLoggedScreenAddr = ""  // [v50] 다음 트립 위해 화면주소 초기화
                }
            }
        }.start()
    }

    // [v50 화면주소] 우버/카카오 네비 화면에서 실제 목적지 주소(POI/도로명)를 추출.
    //   우버 헤더: "크리스찬 디올 성수" + "서울특별시 성동구 연무장5길 7" 형태로 뜬다.
    //   도로명 라인 = (시도) (시군구) (…로/…길) (번지숫자). 번지 숫자가 있어야 확정된 목적지(예상/방향 문구 배제).
    //   반환: POI가 있으면 "POI (구)" 형태, 없으면 "구 도로명 번지". 못 찾으면 null.
    private val reRoadAddr = Regex("([가-힣]+(?:특별시|광역시|특별자치시|특별자치도|도))?\\s*([가-힣]{2,}(?:시|군|구))\\s+([가-힣A-Za-z0-9]+(?:로|길))\\s*(\\d+(?:-\\d+)?)")
    private fun extractScreenAddress(lines: List<String>): String? {
        try {
            for (i in lines.indices) {
                val ln = lines[i]
                if (ln.contains("방향") || ln.contains("남음") || ln.contains("서쪽") || ln.contains("동쪽") || ln.contains("남쪽") || ln.contains("북쪽")) continue // 네비 안내/예상문구 제외
                val m = reRoadAddr.find(ln) ?: continue
                val gu = m.groupValues[2]         // 성동구
                val road = m.groupValues[3]       // 연무장5길
                val no = m.groupValues[4]         // 7
                val roadShort = "$gu $road $no"
                // POI: 바로 앞 줄이 짧은 이름(주소/숫자/UI키워드 아님)이면 사용
                var poi = ""
                if (i > 0) {
                    val prev = lines[i - 1].trim()
                    val isName = prev.length in 2..24 && prev.any { it in '가'..'힣' } &&
                        !prev.contains("특별시") && !prev.contains("광역시") && !reRoadAddr.containsMatchIn(prev) &&
                        !prev.contains("길안내") && !prev.contains("방향") && !prev.contains("요금") && !prev.contains("결제") &&
                        !prev.contains("분") && !prev.contains("km") && !prev.contains("m ") && !prev.any { it.isDigit() && prev.length < 5 }
                    if (isName) poi = prev
                }
                return if (poi.isNotBlank()) "$poi ($gu)" else roadShort
            }
        } catch (e: Exception) {}
        return null
    }

    // [v3.1 수정] Nominatim 직접 호출 (서버 경유 제거)
    // [주소통일] 카카오 좌표→행정동+지번(서버가 KAKAO_REST_KEY로 처리). 구단위 폴백 제거 → '역삼동 823-24' 형태로 통일.
    private fun reverseGeocode(lat: Double, lng: Double): String? {
        try {
            // [고시 제6조③ 2026-08-27] user_id 를 함께 보낸다.
            //  취급대장은 "누구 위치를 언제 무슨 목적으로 취급했는가"를 확인할 수 있어야 하는데,
            //  토큰이 없는 구버전 계정에서는 주체가 null 로 남아 확인이 안 됐다.
            //  (토큰이 있으면 서버가 그쪽을 우선 쓴다. 이건 없을 때의 보조수단이다.)
            val uidQ = try {
                val u = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") ?: ""
                if (u.isNotBlank()) "&user_id=$u" else ""
            } catch (e: Exception) { "" }
            val conn = (URL("$SERVER_URL/api/geocode/reverse?x=$lng&y=$lat$uidQ").openConnection().apply {
                com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") }
            } as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("User-Agent", "CallRadar/1.0")
            }
            val raw = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val j = JSONObject(raw)
            if (j.optBoolean("ok", false)) {
                /* [2026-11-14] region 에서 **시**를 주워둔다.
                 *  여기 오는 region 은 "서울특별시 서초구 양재동" 처럼 1·2·3단계가 다 들어 있는데,
                 *  지금까지 마지막 토큰(동)만 쓰고 나머지를 버렸다 — 시 이름이 운행마다 폰에
                 *  왔다가 그냥 사라졌다. 그걸 운행에 실어 보내면 서버가 지오코딩 캐시를 조인하거나
                 *  과거 기록을 되짚을 필요가 없고, 캐시에 없던 좌표의 구멍도 메워진다.
                 *  거점과 비교하면 '시내/나가는콜/귀로'를 콜 잡는 순간 가릴 수 있다. */
                j.optString("region", "").let { reg ->
                    com.callradar.app.HomeBase.cityOfRegion(reg)?.let { lastGeoCity = it }
                }
                val short = j.optString("short", "")
                if (short.isNotBlank()) return short
                val dong = j.optString("dong", "")
                if (dong.isNotBlank()) return dong
                val region = j.optString("region", "")
                if (region.isNotBlank()) return region.substringAfterLast(" ") // 마지막 토큰 = 동
            }
        } catch (e: Exception) {
            Log.e(TAG, "카카오 역지오코딩 실패(→OSM 폴백): ${e.message}")
        }
        return reverseGeocodeOsm(lat, lng)
    }

    // 폴백: 카카오 키/서버 실패 시 OSM Nominatim (동 우선, 없으면 구).
    private fun reverseGeocodeOsm(lat: Double, lng: Double): String? {
        return try {
            val conn = (URL("https://nominatim.openstreetmap.org/reverse?format=json&lat=$lat&lon=$lng&zoom=16&addressdetails=1&accept-language=ko").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 10000
                setRequestProperty("User-Agent", "CallRadar/1.0")
            }
            val raw = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val json = JSONObject(raw)
            val addr = json.optJSONObject("address")
            val neighbourhood = addr?.optString("neighbourhood", addr.optString("residential", addr.optString("quarter", ""))) ?: ""
            val district = addr?.optString("borough", addr.optString("suburb", "")) ?: ""
            val city = addr?.optString("city", addr.optString("county", "")) ?: ""
            // 동 우선 반환(구는 마지막 수단)
            neighbourhood.ifEmpty { district }.ifEmpty { city }.ifEmpty { null }
        } catch (e: Exception) {
            Log.e(TAG, "역지오코딩 실패: ${e.message}")
            null
        }
    }

    /**
     * [v3.1x] 우버 "진짜 요금 화면" 판별 (허용 목록 방식)
     * 우버 앱은 대기/지도/평가 화면 상단에 그날 누적수입(₩104,848 등)을 항상 띄운다.
     * 차단 목록으로 거르면 새 화면이 뜰 때마다 뚫리므로, 요금을 읽어도 되는 화면만 명시한다.
     *
     * 실제 요금이 표시되는 화면은 두 개뿐 (사용자 확인):
     *   1) "미터 요금만 입력" + ₩금액 + "확인하고 계속하기"   (자동/직접결제 공통)
     *   2) "수금" + ₩금액 + "일반 콜 완료"                    (직접결제만)
     * 그 외(홈/지도/평가/오늘수입/마지막운행/합산)는 전부 요금이 아니다.
     */
    /**
     * [v3.1x3 / 2026-10-21] 우버가 요금 화면 문구를 바꿨다 — 허용목록이 전부 어긋났다.
     *
     *  실측(기사 25명 디버그로그): 우버 요금화면으로 보이는 END_SCREEN **304건 중 304건이 차단**(100%).
     *  기존 목록의 "미터 요금만 입력"·"수금"·"콜 완료"·"운행 완료"가 **한 건도 안 나온다**.
     *  지금 실제로 오는 문구는 둘뿐이다:
     *    A) "손님이 직접결제 하셨나요? 미터기 요금 101,040 통행 요금 0 …"        (약 150건)
     *    B) "입력하신 요금이 맞습니까? 30,900원 미터기 요금 30,900원 통행 요금 0원 …" (약 71건)
     *  → 최근 14일 우버 운행의 금액없음이 24.9%(카카오T 9.5%)인 원인이 이것이다.
     *
     *  고치는 방식: 옛 문구는 그대로 두고(구버전 우버 회귀 방지) 새 문구를 더한다.
     *  마커는 "미터기 요금"으로 잡는다 — A·B 두 화면에 모두 있고, 네비 화면의
     *  "요금 입력하기"(금액 없음)에는 없어서 오탐이 안 난다.
     */
    private fun isUberFareScreen(allText: String): Boolean {
        val meterInput = allText.contains("미터 요금만 입력") || allText.contains("확인하고 계속하기")
        val collect = allText.contains("수금") || allText.contains("콜 완료") ||
            allText.contains("운행 완료") || allText.contains("운행완료")
        // [v3.1x3] 현행 우버 문구
        val meterConfirm = allText.contains("미터기 요금") || allText.contains("입력하신 요금이 맞습니까")
        return meterInput || collect || meterConfirm
    }

    /**
     * [v3.1x3] "미터기 요금 101,040" 에서 **바로 뒤 숫자**를 집는다.
     *  일반 파서(FARE_PATTERNS, 최댓값 채택)에 맡기면 안 되는 화면이다:
     *   · A 화면은 "통행 요금 0" 이 같이 있어 통행료를 요금으로 집을 수 있고,
     *   · B 화면은 맨 앞 "30,900원"이 **미터+통행 합계**라 통행료가 매출에 섞인다.
     *  통행료는 tolls.js 가 따로 계산하므로 여기서는 미터요금만 가져간다.
     */
    private fun uberMeterFare(allText: String): Int {
        val m = UBER_METER_FARE.find(allText) ?: return 0
        return m.groupValues[1].replace(",", "").toIntOrNull() ?: 0
    }

    private fun extractFare(lines: List<String>): Int = extractFare(lines, null)

    /**
     * [v99 #12559] 우버 요금 하한.
     *  우버는 기사가 **타이핑하는 중인 입력칸**을 읽는다. 21,500 을 치는 동안 2,150 같은 중간값이
     *  그대로 잡혀 서버에 굳는다(실측: 47분 서울 운행이 2,150원으로 기록됨).
     *  미터요금은 전국 어느 지역 기본요금(3,800~4,800)보다 낮을 수 없으므로 3,000 미만은 중간값으로 본다.
     *  ★ 이 하한은 **우버의 요금 입력·완료 경로에서만** 쓴다. extractFare 전체에 걸면
     *    카카오·티머니의 확정 요금 화면까지 영향을 받아 회귀가 난다(그쪽은 타이핑을 읽지 않는다).
     */
    private fun uberFloor(v: Int): Int = if (v in 1..2999) 0 else v

    private fun extractFare(lines: List<String>, pkg: String?): Int {
        val allTextRaw = lines.joinToString(" ")

        // [v3.1x] 우버는 지정된 요금 화면에서만 금액을 읽는다 (허용 목록)
        // 대기화면 지도 상단의 "오늘 수입 / 마지막 운행 / 오늘의 합산" 등은 특정 시점에만 떠서
        // 차단 목록으로는 놓치기 쉽다 → 아예 요금 화면이 아니면 0.
        if (pkg == UBER && !isUberFareScreen(allTextRaw)) return 0

        // [v3.1x3] 현행 우버 요금화면은 "미터기 요금 N" 이 정답이다 — 일반 파서보다 먼저 쓴다.
        //  일반 파서는 최댓값을 집으므로 B 화면의 합계(미터+통행)를 매출로 넣어버린다.
        if (pkg == UBER) {
            val meter = uberMeterFare(allTextRaw)
            if (meter > 0) return uberFloor(meter)
        }

        // 평가화면/홈화면 누적수입 방어 (우버 외 플랫폼 및 pkg 미지정 호출 대비)
        // [v55 #468] 홈 대시보드의 '오늘 누적 수입(예 ₩267,519)'을 요금으로 오긁는 것 차단.
        //  '홈+오늘' 조합만으론 "홈 ₩251,293 안전 도구 키트…"(오늘 글자 없는 변형)를 놓침 → 대시보드 고유 마커도 추가.
        val isRatingOrHome = (allTextRaw.contains("라이더") && allTextRaw.contains("평가")) ||
            (allTextRaw.contains("별점") && allTextRaw.contains("탭하세요")) ||
            (allTextRaw.contains("홈") && allTextRaw.contains("오늘")) ||
            allTextRaw.contains("안전 도구 키트") || allTextRaw.contains("운행 리스트") ||
            allTextRaw.contains("운행 명세서") || allTextRaw.contains("운행 플래너") ||
            allTextRaw.contains("수입 동향") || allTextRaw.contains("Uber Pro")
        if (isRatingOrHome) return 0

        // "통행 요금" 줄 제거 - 파싱 혼선 방지 (미터기/결제 요금만 사용)
        /* ★ [2026-12-03] 통행료 **라벨 줄만** 빼고 금액 줄("+₩3,200")은 남기고 있었다.
         *  우버 미터칸이 ₩0 인 첫 프레임에서 메인 루프가 0을 내면 여기로 떨어지는데,
         *  그러면 통행료가 미터요금으로 잡혀 UBER_METER_END 가 그 금액으로 운행을 마감할 수 있다.
         *  (12/02 에 메인 루프는 막았지만 이 폴백이 그 수정을 우회했다.) 라벨 다음 줄도 뺀다. */
        //  단, '+' 로 시작하는 금액 줄만 뺀다 — 통행료는 늘 "+₩3,200" 꼴이고, 다음 줄이 미터 금액인 배치도 있을 수 있다.
        val tollNext = lines.indices.filter { lines[it].contains("통행") }.map { it + 1 }
            .filter { lines.getOrNull(it)?.trim()?.startsWith("+") == true }.toSet()
        val filteredLines = lines.filterIndexed { idx, it ->
            idx !in tollNext &&
            !it.contains("지급") && !it.contains("미션") && !it.contains("포인트") && !it.contains("통행")
        }
        // 거리(103,362m / 66.4km)·시간(57분)·좌표 등을 요금으로 오인하지 않도록 제거
        val cleaned = filteredLines.joinToString(" ")
            .replace(Regex("통행\\s*요금\\s*[0-9,]*"), " ")
            .replace(Regex("최종\\s*금액\\s*[₩\\s]*[0-9,]*"), " ")
            .replace(Regex("[0-9,.]+\\s*km"), " ")
            .replace(Regex("[0-9,]+\\s*m(?![0-9])"), " ")
            .replace(Regex("[0-9]+\\s*분"), " ")
            .replace(Regex("[0-9]+\\s*시간"), " ")
        var maxFare = 0
        for (pattern in FARE_PATTERNS) {
            val matches = pattern.findAll(cleaned)
            for (m in matches) {
                val amount = m.groupValues[1].replace(",", "").toIntOrNull() ?: 0
                if (amount in 1000..500000 && amount > maxFare) maxFare = amount
            }
        }
        return maxFare
    }

    /* ═══ 접근성이 왜 풀리는지 재는 장치 (2026-09-03 유저 103 제보) ══════════════════
     *
     *  제보: "사용 중에 접근성이 풀린다."
     *  서버 실측(30일): 103 기사 **재연결 100회**(하루 3.3회). 그런데 20명이 같은 상태고
     *  1번(156회)·592번(105회)이 더 잦다. 103의 자동기록 누락률은 **1%**(자동 280/수동 4)라
     *  기록 손실로는 거의 안 이어지고 있다 — 체감은 사실이지만 원인이 뭔지 몰랐다.
     *
     *  ★ 못 재고 있던 이유: `onServiceConnected`(붙을 때)만 서버로 보냈다.
     *    그래서 '몇 번 되살아났나'는 알아도 **'얼마나 죽어 있었나'**, 그리고 결정적으로
     *    **왜 죽었나**를 몰랐다. 재연결 사이의 긴 공백은 오히려 '계속 정상'이라는 뜻이라
     *    그걸로는 판별이 안 된다.
     *
     *  ★ 판별 원리 — **끊김 콜백이 오는지 여부**가 두 원인을 갈라낸다.
     *      · 기사/OS가 접근성을 **끔** → onUnbind·onDestroy 가 호출된다 (정상 종료 경로)
     *      · 안드로이드가 **프로세스를 죽임** → 콜백이 아예 안 온다 (SIGKILL)
     *    그래서 끊길 때 `acc_off_at` 을 남긴다. 다음 연결에서
     *      그 값이 있으면 → ACC_OFF  (설정이 꺼졌던 것)
     *      없으면        → ACC_KILL  (프로세스가 죽은 것)
     *
     *  ★ 끊기는 순간엔 네트워크가 안 될 수 있다. 그래서 **그때 보내려 하지 않고**
     *    prefs 에 `commit()`(즉시 디스크)로 남겨 **다음 연결 때** 보고한다.
     *    죽은 시점을 알 수 없는 SIGKILL 은 5분 주기 생존 흔적(`acc_seen_at`)으로 하한을 잡는다. */

    /** 서비스가 살아 있다는 흔적. 이벤트마다 쓰면 I/O 폭주라 5분에 한 번만 쓴다. */
    private fun touchAlive() {
        val now = System.currentTimeMillis()
        if (now - lastAliveWrite < ALIVE_WRITE_INTERVAL) return
        lastAliveWrite = now
        try { getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit().putLong("acc_seen_at", now).apply() } catch (e: Exception) {}
    }

    /** 끊김을 디스크에 박아둔다. 이 흔적이 있으면 '설정이 꺼진 것', 없으면 '프로세스가 죽은 것'이다. */
    private fun markAccOff(from: String) {
        try {
            val p = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val working = p.getLong("work_start", 0L) > 0L
            p.edit().putLong("acc_off_at", System.currentTimeMillis()).commit()   // apply 가 아니라 commit — 곧 죽을 수 있다
            sendDebugLog("ACC_DISCONNECT", "$from | 근무중=$working | 트립=#$lastTripId")
        } catch (e: Exception) {}
    }

    /** 직전 세션이 어떻게 끝났는지 다음 연결에서 보고한다. */
    private fun reportPreviousOutage() {
        try {
            val p = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
            val offAt = p.getLong("acc_off_at", 0L)
            val seenAt = p.getLong("acc_seen_at", 0L)
            val working = p.getLong("work_start", 0L) > 0L
            val now = System.currentTimeMillis()
            when {
                offAt > 0L ->
                    sendDebugLog("ACC_OFF", "설정 꺼졌었음 | ${(now - offAt) / 60000L}분 | 근무중=$working")
                // 흔적은 있는데 끊김 콜백이 없었다 = 프로세스 사망. 5분 주기 흔적이라 실제 공백은 이보다 짧을 수 있다.
                seenAt > 0L && now - seenAt > 60_000L ->
                    sendDebugLog("ACC_KILL", "프로세스 사망 | 마지막 흔적 ${(now - seenAt) / 60000L}분 전 | 근무중=$working")
            }
            /* [2026-11-17] 공백이 길면 **기사에게 알린다.** 여태 로그만 남기고 조용했다.
             *  실측(내 계정 7일): 11/16 06시에 397분(6시간 37분) 공백, 그것도 근무 중이었다.
             *  그 시간 동안 콜 감지가 통째로 멈췄는데 화면은 아무 말이 없었다 —
             *  기사는 그날 매출이 왜 비는지 알 길이 없다.
             *  배터리 최적화는 이미 제외돼 있었고(대기버킷 5=면제) 그래도 죽었다.
             *  삼성 One UI 의 '잠자는 앱'이나 메모리 부족이 남은 용의자다.
             *  원인을 못 막더라도 **비었다는 사실은 알려야** 기사가 그 구간을 손으로 채운다. */
            val gapMin = when {
                offAt > 0L -> (now - offAt) / 60000L
                seenAt > 0L -> (now - seenAt) / 60000L
                else -> 0L
            }
            /* ★★ [2026-11-25 기사 제보] "업뎃 이후로 **아침마다** 이런 알림이 보이네요.
             *                              물론 전 취침 중이었습니다."
             *  실물: 오전 6:17 에 "자동기록이 34분 꺼져 있었어요" — 자는 동안 울렸다.
             *
             *  원인: 11/17 에 이 알림을 넣으면서 **근무 중인지 안 봤다.** gapMin >= 30 이면 무조건 울렸다.
             *  삼성 One UI 의 '잠자는 앱'은 밤새 접근성 서비스를 재우고 아침에 깨운다 —
             *  그게 정상 동작인데, 깨어날 때마다 "끊겼었어요"를 IMPORTANCE_HIGH 로 쏜 것이다.
             *  자는 사람을 깨우는 알림은 곧 꺼지는 알림이고, 꺼진 알림은 없는 알림이다.
             *  정작 **진짜 필요한 때**(근무 중 6시간 37분 공백, 11/16 실측)에 안 보게 된다.
             *
             *  고치는 기준: **그 공백이 운행 흐름을 끊었을 때만** 알린다.
             *   · 근무 중이어야 하고(work_start > 0),
             *   · 마지막 운행이 3시간 안쪽이어야 한다.
             *  두 번째 조건이 필요한 이유 — 퇴근을 안 누르고 자는 기사가 많다(42시간 세션 사고가 그것이다).
             *  그러면 work_start 가 밤새 살아 있어 첫 조건만으로는 아침 알림을 못 막는다.
             *  운행이 방금까지 있었다는 건 기사가 깨어서 일하고 있었다는 뜻이고, 그때 끊긴 건 진짜 사고다.
             *
             *  로그(ACC_OFF/ACC_KILL)는 조건과 무관하게 그대로 남는다 — 원인 추적은 계속한다. */
            val lastTripAt = p.getLong("last_trip_at", 0L)
            val recentlyDriving = lastTripAt > 0L && now - lastTripAt <= 3 * 3600_000L
            if (gapMin >= 30L && seenAt > 0L && working && recentlyDriving) {
                try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                        nm.createNotificationChannel(android.app.NotificationChannel(
                            "callradar_outage", "자동기록 끊김", android.app.NotificationManager.IMPORTANCE_HIGH))
                        val h = gapMin / 60L; val m = gapMin % 60L
                        val span = if (h > 0) "${h}시간 ${m}분" else "${m}분"
                        val txt = "자동기록이 ${span} 꺼져 있었어요" +
                            (if (working) " (근무 중이었습니다)" else "") +
                            ".\n그동안 잡힌 콜이 없습니다 — 기록에서 그 시간대를 확인해 주세요."
                        val n = android.app.Notification.Builder(this, "callradar_outage")
                            .setSmallIcon(android.R.drawable.stat_notify_error)
                            .setContentTitle("\u26A0\uFE0F 자동기록이 끊겼었어요")
                            .setContentText(txt).setStyle(android.app.Notification.BigTextStyle().bigText(txt))
                            .setAutoCancel(true).build()
                        nm.notify(7960, n)
                    }
                } catch (e: Exception) {}
            }
            p.edit().remove("acc_off_at").putLong("acc_seen_at", now).apply()
        } catch (e: Exception) {}
    }

    override fun onUnbind(intent: Intent?): Boolean { markAccOff("onUnbind"); return super.onUnbind(intent) }
    override fun onInterrupt() {
        Log.d(TAG, "NaviIntentReceiver 중단")
        // onInterrupt 는 '해석을 멈춰라'는 신호로, 끊김과 다르다. 상관관계를 보려고 기록만 남긴다.
        try { sendDebugLog("ACC_INTERRUPT", "트립=#$lastTripId") } catch (e: Exception) {}
    }
    override fun onDestroy() { markAccOff("onDestroy"); stopDestUpdateTimer(); super.onDestroy() }
}
