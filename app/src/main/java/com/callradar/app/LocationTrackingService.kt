package com.callradar.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.location.Location
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.*

class LocationTrackingService : Service() {

    companion object {
        private const val TAG = "CallRadar"
        private const val CHANNEL_ID = "callradar_location"
        private const val NOTIF_ID = 3
        private const val IDLE_THRESHOLD_MS = 5 * 60 * 1000L      // 5분 이상 정차
        private const val MOVE_THRESHOLD_M = 500f                   // 500m 이상 이동
        private const val IDLE_SPEED_KMH = 3f                      // 3km/h 이하 = 정차
        private const val MIN_TRIP_DURATION_MS = 3 * 60 * 1000L    // 최소 3분 이상 이동
        private const val ALERT_COOLDOWN_MS = 10 * 60 * 1000L      // 알림 쿨다운 10분

        // GPS 좌표 + 타임스탬프 (스테일 방지)
        var currentLat: Double = 0.0
        var currentLng: Double = 0.0
        var currentSpeed: Float = 0f
        var currentBearing: Float = 0f  // [지도 화살표] 진행 방향(있을 때만 갱신)
        var isMoving: Boolean = false
        var lastLocationTime: Long = 0L  // 마지막 위치 업데이트 시간
    }

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private var isTracking = false

    // 길빵 감지용
    private var idleStartTime = 0L
    private var idleStartLat = 0.0
    private var idleStartLng = 0.0
    private var tripStartTime = 0L
    private var tripStartLat = 0.0
    private var tripStartLng = 0.0
    private var isInPotentialTrip = false
    private var lastAlertTime = 0L

    override fun onCreate() {
        super.onCreate()
        /* [서버 주소 확정] 이 경로는 MainActivity 없이 깨어난다(부팅·알람·접근성·알림).
         *  여기서 안 부르면 이 진입점의 요청이 기본값(운영)으로 나가 검증 환경이 무의미해진다. */
        com.callradar.app.Endpoint.init(this)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        setupLocationCallback()
    }

    /**
     * [v93] 근무 중일 때만 위치를 본다.
     *
     * 예전엔 자동기록 토글이 켜져 있으면 근무와 무관하게 24시간 10초마다 고정밀 GPS를 켰다.
     * 퇴근한 뒤에도, 비번날에도, 자는 동안에도 계속 돌았다(2026-08-26 로그캣 실측).
     *
     * 두 가지가 걸린다:
     *  ① 위치기반서비스사업 신고서에 "근무(운행) 상태인 동안에 한함"으로 신고했다.
     *     신고한 대로 동작하지 않으면 그건 기능 문제가 아니라 신고 위반이다.
     *  ② PRIORITY_HIGH_ACCURACY 10초는 가장 배터리를 먹는 설정이다. 대기 중에 이럴 이유가 없다.
     *
     * 콜이 잡히면 어차피 자동출근이 일어나 근무가 켜지고, 그때 이 서비스가 다시 뜬다.
     * 출발지 좌표는 NaviIntentReceiver가 그 순간 1회 즉시 취득으로 메운다.
     */
    private fun workActive(): Boolean = try {
        getSharedPreferences("callradar_prefs", MODE_PRIVATE).getLong("work_start", 0L) > 0L
    } catch (e: Exception) { true }   // prefs를 못 읽으면 끄지 않는다(기록 유실이 더 나쁨)

    private val gateHandler = android.os.Handler(Looper.getMainLooper())
    private val gateRunnable = object : Runnable {
        override fun run() {
            if (!workActive()) {
                Log.d(TAG, "🛑 미출근/퇴근 상태 → 위치 추적 종료")
                stopSelf()
                return
            }
            gateHandler.postDelayed(this, 60_000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, createNotification())
        // [v93] 미출근인데 올라온 서비스는 바로 내린다(부팅 복원·START_STICKY 재기동 포함).
        if (!workActive()) {
            Log.d(TAG, "🛑 미출근 상태로 기동됨 → 즉시 종료")
            stopForeground(true); stopSelf()
            return START_NOT_STICKY
        }
        startLocationTracking()
        gateHandler.removeCallbacks(gateRunnable)
        gateHandler.postDelayed(gateRunnable, 60_000L)
        return START_STICKY
    }

    private fun setupLocationCallback() {
        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                updateLocation(location)
            }
        }
    }

    /* [2026-11-13 배터리] GPS 간격을 **움직임에 맞춘다.**
     *  지금까지는 정차 중에도 10초마다 고정확도 위치를 받았다. 서 있는 차의 좌표를
     *  10초마다 다시 재는 건 같은 점을 반복해 찍는 일이고, 고정확도 측위가
     *  배터리에서 제일 비싼 동작이다. 교대·식사·대기 시간이 운행일의 상당 부분이다.
     *
     *  정차 중에는 30초로 늦춘다. 잃는 것:
     *   · 궤적 — 손실 없다. 정차 중 점은 전부 같은 자리에 겹친다.
     *   · 움직임 시작 감지 — 최대 30초 늦는다. 길빵 판정은 '5분 이상 정차' 기준이라
     *     30초 지연은 결론을 바꾸지 않는다(IDLE_THRESHOLD_MS = 5분).
     *   · 운행 시작 — 영향 없다. 트립은 접근성 이벤트(클릭)로 열리고 GPS로 열지 않는다.
     *  움직이기 시작하면 즉시 10초로 되돌린다. */
    private val GPS_INTERVAL_MOVING = 10_000L
    private val GPS_INTERVAL_IDLE = 30_000L
    @Volatile private var gpsIntervalNow = 0L

    private fun requestGps(intervalMs: Long) {
        val request = LocationRequest.Builder(
            Priority.PRIORITY_HIGH_ACCURACY, intervalMs
        ).apply {
            setGranularity(Granularity.GRANULARITY_FINE)
            setMaxUpdateDelayMillis(intervalMs + 5_000L)
        }.build()
        try {
            fusedLocationClient.requestLocationUpdates(
                request, locationCallback, Looper.getMainLooper()
            )
            gpsIntervalNow = intervalMs
            isTracking = true
            Log.d(TAG, "✅ GPS 추적 ${intervalMs / 1000}초 간격")
        } catch (e: SecurityException) {
            Log.e(TAG, "위치 권한 없음: ${e.message}")
        }
    }

    private fun startLocationTracking() {
        if (isTracking) return
        requestGps(GPS_INTERVAL_MOVING)
    }

    /** 속도에 따라 간격을 바꾼다. 같은 간격이면 아무것도 하지 않는다(재요청 비용 방지).
     *
     *  [2026-11-15 거리 오류 수정] 처음엔 "연속 2회 정차"면 30초로 내렸다. 그게 틀렸다.
     *   ? 2회면 약 20초다. **신호 대기마다** 30초 모드로 떨어졌다.
     *   ? 30초 모드에서는 30초에 한 점만 찍힌다. 출발해서 다시 10초로 돌아오기까지
     *     그 30초 동안 달린 거리가 **직선 하나**로 기록된다. 시내 주행이면 한 번에
     *     200~400m, 고속도로 진입이면 1km 가까이 깎인다.
     *   ? 하루 신호 대기가 수십 번이니 그만큼 누적된다. 2026-11-15 실측 서울→화성
     *     구간이 실제보다 약 10% 짧게 찍혔다.
     *  고친 방식: **5분 이상 연속 정차**일 때만 30초로 내린다(IDLE_THRESHOLD_MS와 같은 기준).
     *   ? 5분 서 있는 동안은 어차피 제자리라 잃을 거리가 없다. 절전 효과는 긴 대기에
     *     몰려 있으므로 거의 그대로 가져간다.
     *   ? 움직이면 그 즉시 10초로 되돌린다.
     *  궤적 거리는 운행 기록의 근거다. 배터리보다 우선한다. */
    private fun adjustGpsInterval(speedKmh: Float) {
        if (!isTracking) return
        val now = System.currentTimeMillis()
        if (speedKmh > IDLE_SPEED_KMH) {
            gpsIdleSince = 0L
            if (gpsIntervalNow != GPS_INTERVAL_MOVING) requestGps(GPS_INTERVAL_MOVING)
            return
        }
        if (gpsIdleSince == 0L) gpsIdleSince = now
        if (now - gpsIdleSince < IDLE_THRESHOLD_MS) return      // 신호 대기 수준은 건드리지 않는다
        if (gpsIntervalNow != GPS_INTERVAL_IDLE) requestGps(GPS_INTERVAL_IDLE)
    }
    @Volatile private var gpsIdleSince = 0L

    private fun updateLocation(location: Location) {
        currentLat = location.latitude
        currentLng = location.longitude
        currentSpeed = location.speed * 3.6f
        if (location.hasBearing()) currentBearing = location.bearing  // [지도 화살표] 방향
        lastLocationTime = System.currentTimeMillis()  // 타임스탬프 갱신
        isMoving = currentSpeed > IDLE_SPEED_KMH

        val status = when {
            currentSpeed > 30 -> "고속이동"
            currentSpeed > IDLE_SPEED_KMH -> "이동중"
            else -> "정차"
        }
        Log.d(TAG, "📍 위치: $currentLat, $currentLng | 속도: ${currentSpeed.toInt()}km/h | $status")

        adjustGpsInterval(currentSpeed)
         }

    private fun detectUnloggedTrip(location: Location) {
        val now = System.currentTimeMillis()
        val speedKmh = location.speed * 3.6f

        if (speedKmh <= IDLE_SPEED_KMH) {
            // 정차 중
            if (!isInPotentialTrip) {
                // 정차 시작 시점 기록
                if (idleStartTime == 0L) {
                    idleStartTime = now
                    idleStartLat = location.latitude
                    idleStartLng = location.longitude
                }
            } else {
                // 이동하다가 멈춤 → 트립 종료 판단
                val tripDuration = now - tripStartTime
                val results = FloatArray(1)
                Location.distanceBetween(
                    tripStartLat, tripStartLng,
                    location.latitude, location.longitude,
                    results
                )
                val distanceM = results[0]

                if (tripDuration >= MIN_TRIP_DURATION_MS && distanceM >= MOVE_THRESHOLD_M) {
                    // 유효한 이동 감지 → 길빵 알림
                    val durationMin = (tripDuration / 60000).toInt()
                    if (now - lastAlertTime > ALERT_COOLDOWN_MS) {
                        lastAlertTime = now
                        showUnloggedTripAlert(durationMin, distanceM.toInt())
                    }
                }
                isInPotentialTrip = false
                tripStartTime = 0L
                idleStartTime = now
                idleStartLat = location.latitude
                idleStartLng = location.longitude
            }
        } else {
            // 이동 중
            if (!isInPotentialTrip) {
                // 정차 후 이동 시작
                if (idleStartTime > 0 && now - idleStartTime >= IDLE_THRESHOLD_MS) {
                    // 5분 이상 정차했다가 움직임 → 새 트립 시작 가능성
                    isInPotentialTrip = true
                    tripStartTime = now
                    tripStartLat = location.latitude
                    tripStartLng = location.longitude
                    Log.d(TAG, "🚕 잠재적 운행 시작 감지")
                } else {
                    // 짧은 정차 후 이동 → 리셋만
                    idleStartTime = 0L
                }
            }
        }
    }

    private fun showUnloggedTripAlert(durationMin: Int, distanceM: Int) {
        val distanceKm = distanceM / 1000
        Log.d(TAG, "🔔 길빵 알림: ${durationMin}분, ${distanceKm}km")

        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra("openManualEntry", true)
            putExtra("tripDuration", durationMin)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "callradar_unlogged")
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("🚕 방금 ${durationMin}분 이동했어요")
            .setContentText("길빵이었나요? 탭해서 기록하기")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_VIBRATE or NotificationCompat.DEFAULT_SOUND)
            .setContentIntent(pendingIntent)
            .build()

        val nm = getSystemService(NotificationManager::class.java)
        // 채널 생성
        val channel = NotificationChannel(
            "callradar_unlogged",
            "길빵 감지 알림",
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(channel)
        nm.notify(20, notification)
    }

    private fun createNotification(): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID, "콜레이더 위치 추적",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("콜레이더")
            .setContentText("운행 기록 중")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        fusedLocationClient.removeLocationUpdates(locationCallback)
        isTracking = false
        Log.d(TAG, "GPS 추적 종료")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}