package com.callradar.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 확인용 — 복귀 콜 카드를 실기기에서 그대로 띄워본다.
 *
 *  왜 필요한가: 이 카드는 **카카오·우버 화면 위에 뜨는 오버레이**다. 코드로만 보고 내보내면
 *  글자가 잘리는지, 택시앱 버튼을 가리는지, 손가락이 통과하는지를 알 길이 없다.
 *  2026-11-13 제보가 정확히 그 사고였다(운행 배지가 완료 버튼을 덮어 터치를 가로챔).
 *  그래서 콜을 기다리지 않고 바로 띄워 눈으로 본다.
 *
 *  adb shell am broadcast -a com.callradar.app.TEST_HOMEWARD
 *
 *  서버를 타지 않고 **가짜 값으로 그리기만** 한다 — 기록을 건드리지 않는다.
 *  운영에 남겨도 무해하지만(기사가 이 인텐트를 쏠 일이 없다) 확인이 끝나면 지운다.
 */
class TestPopupReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        /* [2026-12-05] 현금 확인 카드 검사용 — 5분·서버 조회를 건너뛰고 바로 띄운다.
         *  adb shell am broadcast -a com.callradar.app.TEST_CASHASK -n com.callradar.app/.TestPopupReceiver --ei trip 0 */
        if (intent?.action == "com.callradar.app.TEST_RESERVE") { ReserveAlert.test(ctx.applicationContext); return }
        if (intent?.action == "com.callradar.app.OWNER_AUTO_ACCEPT") {      // [대표 개인 빌드] adb 로 자동 수락 켜기/끄기
            if (BuildConfig.OWNER_AUTO_ACCEPT && UberReserveAlarm.isOwner(ctx)) {
                val on = intent.getBooleanExtra("on", true)
                ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).edit().putBoolean("owner_auto_accept", on).apply()
                android.util.Log.i("CR_OWNER", "auto_accept=$on")
            }
            return
        }
        if (intent?.action == "com.callradar.app.TEST_UBER_OFFER") { UberReserveAlarm.test(ctx.applicationContext); return }
        if (intent?.action == "com.callradar.app.TEST_NUDGE") { val a = ctx.applicationContext; Thread { DailyNudge.fire(a, true) }.start(); return }
        if (intent?.action == "com.callradar.app.TEST_CASHASK") {
            CashAsk.showForTest(ctx.applicationContext, intent.getIntExtra("trip", 0), intent.getStringExtra("plat") ?: "카카오T")
            return
        }
        if (intent?.action != "com.callradar.app.TEST_HOMEWARD") return
        val sec = intent.getIntExtra("sec", 8)
        /* 브로드캐스트의 ctx 는 onReceive 가 끝나면 쓸 수 없다(ReceiverRestrictedContext).
         *  카드는 메인 스레드에 post 해서 **나중에** 그리므로 그때는 이미 죽은 컨텍스트다.
         *  applicationContext 로 넘긴다 — 첫 시도에서 아무 일도 안 일어난 이유가 이것이었다. */
        HomewardAlert.showForTest(ctx.applicationContext, sec)
    }
}
