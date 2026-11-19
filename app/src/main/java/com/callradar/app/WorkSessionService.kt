package com.callradar.app

// ===== WorkSessionService (2026-07-23) =====
// 근무 세션 거리 미터: 출근 중 GPS로 이동거리를 누적한다. (핸들링 스타일)
// - 위치 포그라운드(FGS type location, 이미 승인된 권한 재사용 → 무심사)
// - 거리는 prefs "work_distance_m"(미터, Float)에 계속 누적 → 앱이 죽어도 이어짐(자가복구)
// - 일시정지=서비스 중지(누적 멈춤), 재개=서비스 시작(이어서 누적), 퇴근=중지
// - 백그라운드 추적은 근무 세션 동안만. 종료하면 완전히 멈춤.

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*

class WorkSessionService : Service() {

    private lateinit var fusedClient: FusedLocationProviderClient
    private var callback: LocationCallback? = null
    private var lastLat = Double.NaN
    private var lastLng = Double.NaN
    private var lastLocTs = 0L   // [km멈춤] 직전 위치 시각 — 순간속도로 GPS점프 판정(하드 400m 컷 대체)

    private val CHANNEL_ID = "callradar_worksession"
    private val NOTI_ID = 3101
    private var lastNotiKm = -1f   // [v32] 알림에 마지막 표시한 km — 0.1km 이상 늘 때만 갱신(스팸 방지)
    private var lastTrackTs = 0L    // [v32] 궤적 점 마지막 기록 시각(저빈도 샘플링)
    private var lastEventChk = 0L   // [GPS행사알림] 주변 대형행사 체크 주기(10분)
    /* [명함 호출 2026-11-17] 호출 확인은 위치 콜백에 얹으면 안 된다.
     *  위치 콜백은 정차하면 5분 간격으로 떨어진다(GPS 절전). 그런데 "지금 여기로 와주세요"는
     *  손님이 길에 서서 기다리는 중이다 — 10분 뒤에 알면 이미 다른 택시를 탔다.
     *  그래서 근무 중에는 시간으로 돈다. 90초. */
    private val bookHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val bookTick = object : Runnable {
        override fun run() {
            checkNewBookings()
            bookHandler.postDelayed(this, 90_000L)
        }
    }
    private var locThread: android.os.HandlerThread? = null   // [v33] 위치 콜백·DB를 메인 스레드 밖에서 처리(ANR 방지)

    override fun onBind(intent: Intent?): IBinder? = null

    private fun prefs() = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)

    override fun onCreate() {
        super.onCreate()
        /* [서버 주소 확정] 이 경로는 MainActivity 없이 깨어난다(부팅·알람·접근성·알림).
         *  여기서 안 부르면 이 진입점의 요청이 기본값(운영)으로 나가 검증 환경이 무의미해진다. */
        com.callradar.app.Endpoint.init(this)
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        locThread = android.os.HandlerThread("worksession-loc").apply { start() }   // [v33] 위치 콜백 전용 백그라운드 루퍼
        // [v32] 오래된 궤적 정리(7일 이전) — 저장 누수 방지. [v33] 메인 스레드 밖에서.
        /* [2026-11-13] 31일 → 365일.
         *  궤적은 이제 폰에만 남는다(서버 백업 기본 끔). 폰 저장공간은 좌표 한 점이 수십 바이트라
         *  1년을 담아도 몇십 MB다 — 서버 한 벌을 더 들고 있던 이유가 사라졌으니 보관을 늘린다.
         *  보관일수는 설정으로 바꿀 수 있다(track_retain_days). */
        Thread { try {
            val days = getSharedPreferences("callradar_prefs", MODE_PRIVATE).getInt("track_retain_days", 365).coerceIn(7, 1825)
            com.callradar.app.LocalTrackDatabase.getInstance(this).purgeBefore(System.currentTimeMillis() - days.toLong() * 86400_000L)
        } catch (e: Exception) {} }.start()
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fine = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasLoc = fine || coarse
        // [크래시 방지] location 타입 FGS는 위치권한이 있어야만 시작 가능(Android 14+). 없으면 타입 없이 시작(계약 충족)→즉시 종료.
        startForegroundSafe(hasLoc)
        if (!hasLoc) { stopSelf(); return START_NOT_STICKY }
        // 재개/재시작 시 이전 좌표는 버림(정지 구간을 거리에 안 더함)
        lastLat = Double.NaN; lastLng = Double.NaN; lastLocTs = 0L
        try {
            callback?.let { fusedClient.removeLocationUpdates(it) }
            val cb = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    val loc = result.lastLocation ?: return
                    onNewLocation(loc)
                }
            }
            callback = cb
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 4000L)
                .setMinUpdateIntervalMillis(2000L)
                .setMinUpdateDistanceMeters(5f)
                .build()
            fusedClient.requestLocationUpdates(req, cb, (locThread?.looper ?: Looper.getMainLooper()))   // [v33] 백그라운드 루퍼에서 콜백 → DB/거리계산 메인 스레드 밖
        } catch (e: Exception) {}
        // [명함 호출 2026-11-17] 근무 중 90초마다 새 호출 확인. 재시작돼도 중복으로 돌지 않게 먼저 떼고 건다.
        try {
            bookHandler.removeCallbacks(bookTick)
            bookHandler.postDelayed(bookTick, 15_000L)
        } catch (e: Exception) {}
        return START_STICKY
    }

    private fun onNewLocation(loc: Location) {
        // [2026-09-03 유저 103] 근무 중 접근성이 꺼졌는지 여기서 함께 확인한다.
        //  별도 타이머를 안 돌리려고 위치 콜백에 얹었다(배터리 부담 0). 상태가 바뀔 때만 알림이 간다.
        checkAccessibility()
        // [모의 위치 차단] Fake GPS 앱으로 만든 좌표는 기록하지 않는다.
        //  ① 거리·궤적이 오염되면 본인 통계가 망가지고 ② 집단 데이터(레이더·귀로 전망)까지 왜곡되며
        //  ③ 랭킹이 무의미해진다. 콜레이더의 모든 분석은 '실제로 뛴 기록'이라는 전제 위에 서 있다.
        if (isMockLocation(loc)) {
            val p = prefs()
            val cnt = p.getInt("mock_gps_count", 0) + 1
            p.edit().putInt("mock_gps_count", cnt).putLong("mock_gps_last", System.currentTimeMillis()).apply()
            // 한 세션에서 처음 감지될 때만 한 번 알린다(계속 울리면 소음)
            if (cnt == 1 || cnt % 200 == 0) notifyMockGps()
            return
        }
        // 정확도 나쁜 값(터널·실내 튐)은 버림.
        // [궤적버그] 50m→150m: '대략적 위치'만 허용한 유저는 정확도 100m+라 예전엔 모든 점이 버려져 궤적이 통째로 비었음.
        //  150m로 완화해 근사 위치도 점이 쌓이게(궤적은 거칠어도 남게). 순간속도 필터가 GPS 점프는 계속 차단.
        if (loc.hasAccuracy() && loc.accuracy > 150f) return
        val lat = loc.latitude; val lng = loc.longitude
        val nowMs = System.currentTimeMillis()
        if (!lastLat.isNaN() && !lastLng.isNaN() && lastLocTs > 0L) {
            val out = FloatArray(1)
            Location.distanceBetween(lastLat, lastLng, lat, lng, out)
            val d = out[0]
            val dtSec = (nowMs - lastLocTs) / 1000.0
            val speed = if (dtSec > 0.0) d / dtSec else Double.MAX_VALUE   // m/s
            // [km멈춤 버그] 예전엔 절대거리 5~400m만 누적 → 업데이트 간격이 벌어지는 장거리·고속 주행에서
            //  한 구간이 400m를 넘어 '전부 GPS점프로 오판·폐기' → 누적이 멈춤(예: 60km에서 정지, 300km 달려도 그대로).
            //  이제 '순간속도'로 판정: 5m 이상 이동 + 60m/s(216km/h) 이하 + 단일구간 20km 이하면 정상 이동으로 누적.
            // [v54 거리버그] dtSec 게이트 추가 — 도즈/GPS 공백 뒤 멀리 튄 점은 dt가 커서 '저속'으로 보여 속도게이트를 통과,
            //   정지 중에도 20km씩 붙어 하루 900km까지 누적되던 버그. 연속 업데이트(≤60초)만 실이동으로 인정.
            // [v59 거리버그] 게이트 강화(548km 오누적): 속도 60→40m/s(144km/h·택시현실), 단일구간 20km→3km(dt≤60s×40m/s=2.4km라 3km면 충분). GPS 튐·드리프트 차단.
            if (d >= 5f && speed <= 40.0 && d <= 3000f && dtSec <= 60.0) {
                /* ★ [근무 게이트 — 2026-10-05] 근무 상태가 아니면 거리를 늘리지 않는다.
                 *
                 *  대표 제보: 출퇴근 한 번인데 12.9시간에 906.5km 가 찍혔다(work_sessions_log #2049).
                 *  속도·거리·dt 게이트는 이미 세 번 강화했는데도 또 났다. 공통점은 전부
                 *  「점 하나하나는 그럴듯한데 근무가 아닌 동안 쌓였다」는 것이다.
                 *  이 서비스는 지금까지 '자기가 떠 있으면 누적한다'였고, 근무 상태를 본 적이 없다.
                 *
                 *  단일 boolean 을 믿지 않는다(지시서). 근무 계약 세 가지를 다 본다:
                 *    work_start  > 0  출근한 상태인가
                 *    work_pause_start == 0  일시정지가 아닌가
                 *    meter_local == true    이 폰이 미터 소유자인가(두 기기 이중 누적 차단)
                 *
                 *  ★ 자동 보정은 하지 않는다. 막기만 하고, 막았다는 사실을 센다(지시서 8장). */
                val p0 = prefs()
                val offDuty = p0.getLong("work_start", 0L) <= 0L
                val isPaused = p0.getLong("work_pause_start", 0L) > 0L
                val notOwner = !p0.getBoolean("meter_local", false)
                /* [서브폰 궤적 2026-11-18] notOwner 는 이제 **거리만** 막는다(궤적은 계속 쌓인다).
                 *
                 *  대표: "서브도 같이 출근이 되야지."
                 *  투폰 세션 동기화는 예전부터 있었지만, pull 로 출근이 넘어와도 미터 서비스를
                 *  안 켰다 — 두 폰이 거리를 이중으로 쌓는 걸 막으려고. 그런데 **궤적을 기록하는 게
                 *  바로 그 서비스**라서 서브폰은 출근 상태만 받고 궤적이 통째로 비었다.
                 *
                 *  그래서 서비스는 켜되, 미터 주인이 아닌 폰은 거리 누적만 건너뛴다.
                 *  거리와 궤적은 원래 다른 블록이라 이렇게 가를 수 있다.
                 *    · 출근을 누른 폰   : meter_local=true  → 거리 O, 궤적 O
                 *    · pull 로 받은 폰  : meter_local=false → 거리 X, 궤적 O
                 *
                 *  ★ 2026-10-05 에 이 게이트를 켰다가 되돌린 적이 있다. 자동출근 경로 둘이
                 *    meter_local 을 안 넣어서 정상 거리가 통째로 막혔기 때문이다(실측 8.07m).
                 *    그 둘은 이후 meter_local=true 를 넣도록 고쳐졌고, 출근 버튼 경로도 넣는다.
                 *    그래도 못 찾은 경로가 있을 수 있어 **막은 횟수를 계속 센다** —
                 *    dist_blocked_notowner 가 크게 늘면 그 경로를 찾아야 한다는 신호다. */
                if (notOwner) {
                    p0.edit()
                        .putInt("dist_blocked_notowner", p0.getInt("dist_blocked_notowner", 0) + 1)
                        .putFloat("dist_blocked_m_notowner", p0.getFloat("dist_blocked_m_notowner", 0f) + d)
                        .putLong("dist_blocked_last", nowMs).apply()
                    lastLat = lat; lastLng = lng; lastLocTs = nowMs
                    // return 하지 않는다 — 아래 궤적 기록은 이 폰에서도 계속되어야 한다.
                }
                if (offDuty || isPaused) {
                    /* 진짜 방어선은 이 둘이다 — 「퇴근 후」와 「일시정지」(지시서 8장: 비근무 상태 거리 증가 금지).
                     *
                     *  meter_local(다른 폰이 주인)로도 막아봤다가 2026-10-05 실기기에서 되돌렸다.
                     *  자동출근 경로가 둘인데 둘 다 meter_local 을 안 넣고 있어서, 게이트가
                     *  정상 운행 거리를 통째로 막았다(실측 dist_blocked_notowner=1 · 8.07m).
                     *  못 찾은 경로가 또 있을 수 있고, 그때 잃는 것은 기사의 하루 거리다.
                     *  이중 누적(폰 두 대)보다 거리 유실이 훨씬 나쁘다 — 세기만 하고 막지 않는다. */
                    val reason = if (offDuty) "off" else "paused"
                    p0.edit()
                        .putInt("dist_blocked_" + reason, p0.getInt("dist_blocked_" + reason, 0) + 1)
                        .putFloat("dist_blocked_m_" + reason, p0.getFloat("dist_blocked_m_" + reason, 0f) + d)
                        .putLong("dist_blocked_last", nowMs).apply()
                    // ★ work_distance_m 은 여기서 읽지도 쓰지도 않는다. 차단 = 누적값 불변.
                    lastLat = lat; lastLng = lng; lastLocTs = nowMs
                    return
                }
                if (!notOwner) {
                val cur = prefs().getFloat("work_distance_m", 0f)
                // [이상 탐지] 근무 중인데 한 구간이 비현실적으로 크면 센다. 값은 건드리지 않는다.
                if (d > 2000f) {
                    prefs().edit().putInt("dist_jump_count", prefs().getInt("dist_jump_count", 0) + 1)
                        .putFloat("dist_jump_max_m", maxOf(prefs().getFloat("dist_jump_max_m", 0f), d)).apply()
                }
                val nv = cur + d
                prefs().edit().putFloat("work_distance_m", nv).apply()
                // [v32] 알림 실시간 갱신 — 예전엔 시작 때 0.0km로 만든 알림을 안 바꿔서 계속 0.0으로 멈춰 있었음
                val km = nv / 1000f
                if (km - lastNotiKm >= 0.1f) { lastNotiKm = km; updateNoti(km) }
                }
            }
        }
        // [v41 수정] 궤적 브레드크럼 — 20초→4초로 단축. 20초는 점이 너무 성겨 실차/공차 거리가 안 맞고
        //  코너·단거리 트립이 통째로 누락됐음. 위치 업데이트가 2~4초로 오므로 4초 게이트면 대부분의 점을 기록(<5초).
        val now = System.currentTimeMillis()
        if (now - lastTrackTs >= 4_000L) {
            lastTrackTs = now
            // [궤적 실차/공차] 수동 플로팅(ride_active) 또는 자동기록의 탑승 상태(activeTrip+autoBoarded)면 실차.
            //   예전엔 ride_active만 봐서 자동기록 유저의 궤적이 전부 공차(회색)로 찍혔음.
            val loaded = prefs().getBoolean("ride_active", false) ||
                (com.callradar.app.NaviIntentReceiver.activeTripId > 0 && com.callradar.app.NaviIntentReceiver.autoBoarded) ||
                // [유저제보①] 출근 깜빡+콜 운행 시 탑승 클릭 감지를 놓치면 전체가 공차로 찍히던 문제.
                //  플랫폼 콜이 6분 넘게 진행 중이면(픽업 이동은 보통 5분 내) 탑승 신호가 없어도 실차로 간주.
                (com.callradar.app.NaviIntentReceiver.activeTripId > 0 &&
                    com.callradar.app.NaviIntentReceiver.activeTripStartedAt > 0 &&
                    now - com.callradar.app.NaviIntentReceiver.activeTripStartedAt > 6 * 60_000L)
            try { com.callradar.app.LocalTrackDatabase.getInstance(this).addPoint(lat, lng, now, loaded) } catch (e: Exception) {}
        }
        // [GPS행사알림] 근무 중 10분마다 내 위치 7km 내 '오늘 진행 중인 대형 행사' 확인 → 행사당 하루 1회 알림.
        //  "잠실야구장 2.1km — ⚾ KT vs LG · 19:00 시작 · 예상 종료 22:10" — 이동하며 자연히 새 지역 행사를 만나는 구조.
        if (now - lastEventChk >= 10 * 60_000L) {
            lastEventChk = now
            checkNearbyEvents(lat, lng)
        }
        lastLat = lat; lastLng = lng; lastLocTs = nowMs
    }

    // [GPS행사알림] 서버 /api/events/nearby 조회 → 아직 안 알린 행사만 알림(행사당 하루 1회, prefs 기록)
    private fun checkNearbyEvents(lat: Double, lng: Double) {
        Thread {
            try {
                val uid = prefs().getString("user_id", "") ?: ""
                if (uid.isEmpty()) return@Thread
                val body = (java.net.URL("${com.callradar.app.Endpoint.base}/api/events/nearby?lat=$lat&lng=$lng&km=7").openConnection()
                    .apply { com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") } } as java.net.HttpURLConnection)
                    .apply { connectTimeout = 8000; readTimeout = 15000 }.inputStream.bufferedReader().readText()
                val arr = org.json.JSONArray(body)
                if (arr.length() == 0) return@Thread
                val dayKey = (System.currentTimeMillis() + 9 * 3600_000L) / 86400_000L
                val notiKey = "evt_notified_$dayKey"
                val done = (prefs().getString(notiKey, "") ?: "").split(",").filter { it.isNotBlank() }.toMutableSet()
                for (i in 0 until minOf(arr.length(), 3)) {
                    val e = arr.getJSONObject(i)
                    val id = e.optInt("id", 0).toString()
                    if (id in done) continue
                    done.add(id)
                    val title = e.optString("title"); val venue = e.optString("venue"); val km = e.optDouble("km", 0.0)
                    val memo = e.optString("memo").takeIf { it.isNotBlank() && it != "null" }
                    val txt = "${if (venue.isNotBlank() && venue != "null") venue else title} ${km}km — $title" + (memo?.let { " · $it" } ?: "")
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.createNotificationChannel(android.app.NotificationChannel("callradar_events", "주변 대형 행사", NotificationManager.IMPORTANCE_DEFAULT))
                        val n = Notification.Builder(this, "callradar_events")
                            .setSmallIcon(android.R.drawable.ic_menu_compass)
                            .setContentTitle("🎪 근처 대형 행사")
                            .setContentText(txt)
                            .setStyle(Notification.BigTextStyle().bigText(txt))
                            .setAutoCancel(true)
                            .build()
                        nm.notify(7800 + (id.toIntOrNull() ?: 0) % 100, n)
                    }
                }
                prefs().edit().putString(notiKey, done.joinToString(",")).apply()
            } catch (e: Exception) {}
        }.start()
    }

    /* [명함 호출 2026-11-17] 새 호출 확인.
     *  예전엔 /api/bookings/:uid 로 100건을 통째로 받아 매번 전부 훑었다. 10분에 한 번이라
     *  견뎠지만 90초마다 그러면 안 된다 — since 이후의 requested 건만 받는다.
     *  마지막으로 본 id 를 prefs 에 남겨 재시작 후에도 같은 호출을 두 번 알리지 않는다. */
    private fun checkNewBookings() {
        Thread {
            try {
                val uid = prefs().getString("user_id", "") ?: ""
                if (uid.isEmpty()) return@Thread
                val since = prefs().getLong("bookings_last_id", 0L)
                val conn = (java.net.URL("${com.callradar.app.Endpoint.base}/api/bookings/$uid/new?since=$since").openConnection()
                    .apply { com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") } } as java.net.HttpURLConnection)
                    .apply { connectTimeout = 8000; readTimeout = 15000 }
                if (conn.responseCode !in 200..299) return@Thread
                val arr = org.json.JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("items") ?: return@Thread
                var maxId = since
                for (i in 0 until arr.length()) {
                    val b = arr.getJSONObject(i)
                    val id = b.optLong("id", 0L)
                    if (id > maxId) maxId = id
                    val who = b.optString("passenger_name", "").ifBlank { "손님" }
                    val from = b.optString("origin", "").ifBlank { "위치 미상" }
                    val now = b.optBoolean("immediate", false)
                    val memo = b.optString("memo", "").takeIf { it.isNotBlank() && it != "null" }
                    val txt = if (now) {
                        // 즉시 호출은 손님이 길에 서 있다. 어디인지가 제일 먼저 와야 한다.
                        "$from — $who" + (memo?.let { " · $it" } ?: "") + "\n더보기 > 예약에서 수락"
                    } else {
                        val d = b.optString("ride_date", ""); val t = b.optString("ride_time", "")
                        val dest = b.optString("destination", "")
                        "$d $t · $from${if (dest.isNotBlank() && dest != "null") " → $dest" else ""} — $who" +
                            (memo?.let { " · $it" } ?: "") + "\n더보기 > 예약에서 수락"
                    }
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.createNotificationChannel(android.app.NotificationChannel("callradar_booking", "예약·호출 요청", NotificationManager.IMPORTANCE_HIGH))
                        val n = Notification.Builder(this, "callradar_booking")
                            .setSmallIcon(if (now) android.R.drawable.ic_menu_mylocation else android.R.drawable.ic_menu_my_calendar)
                            .setContentTitle(if (now) "\uD83D\uDE95 지금 불렀어요" else "\uD83D\uDCC5 새 예약 요청")
                            .setContentText(txt).setStyle(Notification.BigTextStyle().bigText(txt))
                            .setAutoCancel(true).build()
                        nm.notify(7950 + (id % 40).toInt(), n)
                    }
                }
                if (maxId > since) prefs().edit().putLong("bookings_last_id", maxId).apply()
            } catch (e: Exception) {}
        }.start()
    }

    private fun buildNoti(km: Float): Notification {
        val pi = try {
            val i = packageManager.getLaunchIntentForPackage(packageName)
            PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } catch (e: Exception) { null }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("근무 중 — 거리 기록")
            .setContentText(String.format("이동 거리 %.1f km", km))
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setOnlyAlertOnce(true)   // 갱신 때 소리·진동 없이 조용히 텍스트만 바꿈
            .apply { if (pi != null) setContentIntent(pi) }
            .build()
    }

    // [v32] 누적 거리 반영해 알림 텍스트만 갱신
    private fun updateNoti(km: Float) {
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTI_ID, buildNoti(km)) } catch (e: Exception) {}
    }

    /**
     * [모의 위치 판별] Fake GPS 앱이 만든 좌표인지 확인.
     *  안드로이드 12(API 31)부터는 Location.isMock, 그 이전은 isFromMockProvider().
     *  둘 다 시스템이 표시해 주는 값이라 앱이 따로 추적할 필요가 없다.
     */
    private fun isMockLocation(loc: Location): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) loc.isMock
        else @Suppress("DEPRECATION") loc.isFromMockProvider
    } catch (e: Exception) { false }

    /** 모의 위치가 감지되면 한 번 알려준다 — 기록이 안 되고 있다는 걸 모르면 하루를 통째로 날린다 */
    private fun notifyMockGps() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(android.app.NotificationChannel("callradar_mock", "모의 위치 감지", NotificationManager.IMPORTANCE_HIGH))
                val n = android.app.Notification.Builder(this, "callradar_mock")
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("⚠️ 모의 위치(Fake GPS)가 켜져 있어요")
                    .setContentText("기록이 저장되지 않습니다. 개발자 옵션에서 '모의 위치 앱'을 해제해 주세요.")
                    .setStyle(android.app.Notification.BigTextStyle().bigText(
                        "가짜 위치로는 운행 거리·궤적이 기록되지 않습니다.\n" +
                        "콜레이더의 콜 레이더·귀로 전망은 기사님들의 실제 기록으로 만들어지기 때문에, 조작된 위치는 받지 않습니다.\n" +
                        "설정 → 개발자 옵션 → '모의 위치 앱 선택'을 해제하면 정상 기록됩니다."))
                    .setAutoCancel(true).build()
                nm.notify(90112, n)
            }
        } catch (e: Exception) {}
    }

    /* ═══ 근무 중 접근성 감시 (2026-09-03 유저 103 제보) ══════════════════════════
     *
     *  제보: "사용 중에 접근성이 풀린다."
     *  조사 결과 **막을 방법이 없는 게 핵심 문제가 아니었다.** 안드로이드가 프로세스를 죽이면
     *  시스템이 곧 되살리고(재연결 최소 간격 0분), 103 기사 누락률은 1%에 그쳤다.
     *  진짜 구멍은 **꺼졌는데 기사가 모른다**는 것이었다 —
     *  홈 화면은 prefs 만 보고 "자동 기록 켜짐"이라 말했고, 간편홈엔 감지조차 없었다.
     *
     *  ★ 그런데 화면을 고쳐도 **운행 중엔 폰을 안 본다.** 그래서 도달 경로가 알림뿐이다.
     *    이 서비스는 근무 중에만 포그라운드로 떠 있으니(v93, 위치기반서비스 신고 범위) 감시 위치로 맞다.
     *    위치 콜백이 올 때 같이 확인한다 — 별도 타이머를 돌리지 않아 배터리 부담이 없다.
     *
     *  ★ 알림은 **상태가 바뀔 때 한 번만** 띄운다. 10초마다 오는 콜백에서 매번 띄우면
     *    알림이 폭주해 기사가 앱 알림 자체를 끄게 된다 — 그러면 진짜 알려야 할 때 못 알린다. */
    private var accWarned = false
    private fun checkAccessibility() {
        try {
            val broken = com.callradar.app.AccessibilityState.isBroken(this)
            if (!broken) { accWarned = false; return }
            if (accWarned) return
            accWarned = true
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(NotificationChannel("callradar_acc", "자동기록 중단 알림",
                    NotificationManager.IMPORTANCE_HIGH))
            }
            val pi = android.app.PendingIntent.getActivity(this, 4102,
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, "callradar_acc")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("자동 기록이 꺼졌어요")
                .setContentText("지금부터 운행이 자동으로 안 남습니다. 눌러서 다시 켜 주세요.")
                .setStyle(Notification.BigTextStyle().bigText(
                    "접근성이 꺼져서 자동 기록이 멈췄습니다. 눌러 설정에서 콜레이더를 다시 켜 주세요.\n" +
                    "그때까지 운행은 플로팅 버튼으로 기록할 수 있어요."))
                .setContentIntent(pi).setAutoCancel(true).build()
            nm.notify(4102, n)
            com.callradar.app.Telemetry.log(this, "acc_off_notified", "work_session")
        } catch (e: Exception) {}
    }

    private fun startForegroundSafe(hasLoc: Boolean = true) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CHANNEL_ID, "근무 세션", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
                nm.createNotificationChannel(ch)
            }
            val km = prefs().getFloat("work_distance_m", 0f) / 1000f
            lastNotiKm = km
            val noti = buildNoti(km)
            // 위치권한 있을 때만 location 타입 지정(없으면 타입 지정이 SecurityException → 크래시). 없으면 일반 FGS로 계약만 충족.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasLoc) {
                startForeground(NOTI_ID, noti, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTI_ID, noti)
            }
        } catch (e: Exception) {
            // [원스토어 반려수정] startForegroundService()는 반드시 startForeground()를 한 번은 호출해야 함.
            //  타입 지정 승격이 실패(SecurityException/FGS 제약)하면 여기서 일반 FGS로 폴백해 계약을 충족.
            //  이걸 안 하면 시스템이 'did not start in time' 예외로 앱을 강제 종료시킴(퇴근 전후 크래시 원인 후보).
            try {
                val km2 = prefs().getFloat("work_distance_m", 0f) / 1000f
                startForeground(NOTI_ID, buildNoti(km2))
            } catch (e2: Exception) {
                try { stopSelf() } catch (e3: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        try { callback?.let { fusedClient.removeLocationUpdates(it) } } catch (e: Exception) {}
        callback = null
        try { locThread?.quitSafely() } catch (e: Exception) {}   // [v33] 백그라운드 루퍼 정리
        locThread = null
        try { bookHandler.removeCallbacks(bookTick) } catch (e: Exception) {}   // [명함 호출] 퇴근하면 호출 확인도 멈춘다
        super.onDestroy()
    }
}
