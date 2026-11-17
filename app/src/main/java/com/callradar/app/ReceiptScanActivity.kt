package com.callradar.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.callradar.app.ui.theme.CallRadarTheme
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class ReceiptScanActivity : ComponentActivity() {

    private val SERVER_URL: String get() = com.callradar.app.Endpoint.base
    private val ocrService = ReceiptOcrService()
    private var scanResult by mutableStateOf<ReceiptOcrService.ReceiptResult?>(null)
    private var isProcessing by mutableStateOf(false)
    private var statusMessage by mutableStateOf("영수증을 촬영해주세요")

    /* [대표 제보 2026-11-17] "LPG 영수증 찍어도 숫자가 하나도 안 읽혀."
     *  원인은 판독기가 아니라 **사진이었다.**
     *   ACTION_IMAGE_CAPTURE 를 EXTRA_OUTPUT 없이 부르면 안드로이드는 원본을 주지 않는다.
     *   result.data.extras["data"] 로 오는 건 **미리보기 썸네일**이고, 기기에 따라
     *   가로 100~250px 수준이다. 영수증 한 장이 그 안에 다 들어가면 글자 높이가 1~3px 이다.
     *   사람도 못 읽는다. OcrPrep 이 1200px 로 키워도 없는 획이 생기지는 않는다.
     *   갤러리에서 고른 사진은 1600px 로 읽어서 잘 되던 것과 대조된다 — 같은 판독기였다.
     *  고침: 캐시 파일에 원본으로 찍고, 그 파일을 다운샘플해서 넘긴다. EXIF 회전도 반영한다.
     *   (res/xml/file_paths.xml 에 camera/ 경로는 예전에 선언해 두고 쓰지 않고 있었다.) */
    private var photoUri: android.net.Uri? = null

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val uri = photoUri
        if (uri != null) {
            statusMessage = "영수증 분석 중.."
            Thread {
                val bmp = try { decodeDownsampledBitmap(uri, 2000) } catch (e: Throwable) { null }
                runOnUiThread {
                    if (bmp != null) processReceipt(bmp)
                    else Toast.makeText(this, "사진을 불러오지 못했어요 · 다시 찍어주세요", Toast.LENGTH_SHORT).show()
                }
            }.start()
        } else {
            // 파일 경로를 못 쓴 기기 — 예전처럼 썸네일이라도 받는다(잘 안 읽힌다).
            @Suppress("DEPRECATION")
            val bitmap = result.data?.extras?.get("data") as? Bitmap
            if (bitmap != null) processReceipt(bitmap)
        }
    }

    private val galleryLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            // [크래시 방지] 큰 사진을 메인스레드에서 통째로 디코드하면 OOM/ANR → 백그라운드에서 다운샘플 디코드.
            Thread {
                try {
                    val bmp = decodeDownsampledBitmap(it, 1600)
                    runOnUiThread { if (bmp != null) processReceipt(bmp) else Toast.makeText(this, "이미지를 불러오지 못했어요", Toast.LENGTH_SHORT).show() }
                } catch (e: Throwable) { runOnUiThread { Toast.makeText(this, "이미지가 너무 커요 · 다른 사진으로 시도해 주세요", Toast.LENGTH_SHORT).show() } }
            }.start()
        }
    }

    // 긴 변 maxDim 이하로 표본추출 디코드(메모리 안전). OOM 크래시 방지 + OCR엔 충분.
    private fun decodeDownsampledBitmap(uri: android.net.Uri, maxDim: Int): Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1; while (longEdge / sample > maxDim) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) } ?: return null
        // 카메라는 센서 방향 그대로 저장하고 회전은 EXIF 에만 적는다.
        //  그걸 안 보면 세로로 찍은 영수증이 눕혀진 채 판독기로 간다 — 글자를 못 읽는다.
        return try {
            val deg = contentResolver.openInputStream(uri)?.use { ins ->
                when (android.media.ExifInterface(ins)
                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
            if (deg == 0f) bmp
            else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
                android.graphics.Matrix().apply { postRotate(deg) }, true)
        } catch (e: Throwable) { bmp }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openCamera()
        else Toast.makeText(this, "카메라 권한이 필요합니다", Toast.LENGTH_SHORT).show()
    }

    private var preset: String = ""   // [v31] "가스"/"전기" 원터치 프리셋

    companion object {
        fun start(context: Context, preset: String = "") {
            context.startActivity(Intent(context, ReceiptScanActivity::class.java).apply {
                if (preset.isNotEmpty()) putExtra("preset", preset)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // [2026-09-02] 사용 계측. 이게 없어서 **인사이트가 60일 통계에 한 줄도 없었다** —
        //  안 쓰는 게 아니라 재고 있지 않았다. Activity 로 뜨는 화면은 MoreScreen 의
        //  open_feature 로그를 안 타므로 여기서 직접 찍어야 한다.
        try { com.callradar.app.Telemetry.log(this, "open_screen", "receipt_scan") } catch (e: Exception) {}
        preset = intent.getStringExtra("preset") ?: ""
        if (preset == "가스") statusMessage = "⛽ 가스(LPG) 영수증을 촬영하세요"
        else if (preset == "전기") statusMessage = "🔌 전기충전 영수증을 촬영하세요"
        else if (preset == "지출") statusMessage = "🧾 지출 영수증을 촬영하세요 (자동 분류)"
        setContent {
            CallRadarTheme {
                ReceiptScanScreen()
            }
        }
        // 원터치: 바로 카메라 열기
        if (preset == "가스" || preset == "전기" || preset == "지출") {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera()
            else permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun openCamera() {
        photoUri = null
        val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        try {
            val dir = java.io.File(cacheDir, "camera").apply { mkdirs() }
            // 한 장만 쓰고 버린다. 쌓이면 캐시만 먹는다.
            try { dir.listFiles()?.forEach { if (it.isFile) it.delete() } } catch (e: Exception) {}
            val f = java.io.File(dir, "receipt_${System.currentTimeMillis()}.jpg")
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            photoUri = uri
            i.putExtra(MediaStore.EXTRA_OUTPUT, uri)
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            photoUri = null   // 폴백: 썸네일이라도 받는다
        }
        cameraLauncher.launch(i)
    }

    private fun processReceipt(bitmap: Bitmap) {
        isProcessing = true
        statusMessage = "영수증 분석 중.."
        scanResult = null
        ocrService.processReceipt(bitmap) { result ->
            runOnUiThread {
                isProcessing = false
                // [영수증 인식 개편] 지출 영수증(가스·전기·일반)은 감열지·구겨짐이 많아 온디바이스 OCR 정확도가 낮다.
                //  예전엔 로컬이 '아무 숫자나' 금액으로 잡으면 amount>0이라 AI 폴백이 아예 안 걸려서,
                //  틀린 값이 그대로 확정 → 유저 체감은 "인식 못한다". 이제 지출 계열은 항상 AI 사진 판독을 먼저 태운다.
                val preferVision = (preset == "가스" || preset == "전기" || preset == "지출")
                if (preferVision) {
                    visionFallback(bitmap, result)          // 실패하면 내부에서 로컬 결과로 폴백
                } else if (result != null && result.amount > 0) {
                    scanResult = result
                    statusMessage = "분석 완료!"
                    aiRefine(result)   // [AI] 서버 Claude 보정 — 성공하면 확인화면 값이 더 정확해짐(실패해도 로컬값 유지)
                } else {
                    visionFallback(bitmap, result)
                }
            }
        }
    }

    // [비전 폴백] — 2026-08-27 중지됨
    //
    //  예전엔 사진을 Cloudinary(미국)에 올리고 그 URL을 Anthropic(미국)이 가져가 판독했다.
    //  개인정보처리방침 수탁자 표에는 Render·카카오뿐이었고 제4조엔 "제3자에게 제공하지 않습니다"라고
    //  적혀 있었다. 문서와 실제가 몇 주간 어긋난 채 두 스토어에 배포돼 있었다.
    //  게다가 올라간 사진은 삭제 경로가 없고 unsigned 업로드라 URL만 알면 누구나 열렸다.
    //
    //  이제 사진은 폰 밖으로 나가지 않는다. 로컬 OCR 결과나 수동 입력으로 이어진다.
    //  (서버 /api/ai/receipt-vision 도 게이트로 막아 뒀다. Cloudinary preset 도 Signed 로 잠갔다.)
    private fun visionFallback(bitmap: Bitmap, local: ReceiptOcrService.ReceiptResult?) {
        runOnUiThread { fallbackToManual(local, "금액을 확인해 주세요") }
    }

    @Suppress("unused")
    private fun visionFallbackDisabled(bitmap: Bitmap, local: ReceiptOcrService.ReceiptResult?) {
        isProcessing = true
        statusMessage = "🔍 AI가 사진을 직접 읽는 중.. (몇 초)"
        Thread {
            try {
                val url: String? = null
                if (url == null) { runOnUiThread { fallbackToManual(local, "사진 업로드 실패(네트워크)") }; return@Thread }
                val json = JSONObject().apply { put("url", url) }
                val conn = (URL("$SERVER_URL/api/ai/receipt-vision").openConnection().apply {
                    com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply {
                    requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    doOutput = true; connectTimeout = 12000; readTimeout = 40000
                }
                conn.outputStream.write(json.toString().toByteArray(Charsets.UTF_8))
                val code = conn.responseCode
                val body = if (code in 200..299) conn.inputStream.bufferedReader(Charsets.UTF_8).readText() else ""
                conn.disconnect()
                if (code in 200..299 && body.isNotBlank()) {
                    val o = JSONObject(body)
                    val amt = o.optInt("amount", 0)
                    if (amt <= 0) { runOnUiThread { fallbackToManual(local, "금액을 못 읽었어요") }; return@Thread }
                    val cat = o.optString("category", "기타")
                    val type = when (cat) { "LPG", "전기충전" -> ReceiptOcrService.ReceiptType.LPG; "정비" -> ReceiptOcrService.ReceiptType.REPAIR; "세차" -> ReceiptOcrService.ReceiptType.WASH; "주차" -> ReceiptOcrService.ReceiptType.PARKING; "식비" -> ReceiptOcrService.ReceiptType.FOOD; "통행료" -> ReceiptOcrService.ReceiptType.HIPASS; else -> ReceiptOcrService.ReceiptType.UNKNOWN }
                    val vr = ReceiptOcrService.ReceiptResult(
                        type = type, typeName = cat, amount = amt, time = "",
                        date = o.optString("date", local?.date ?: ""),
                        memo = o.optString("station", ""), rawText = local?.rawText ?: "(AI 비전 판독)",
                        liters = o.optDouble("liters", 0.0).toFloat(),
                        pricePerLiter = o.optInt("price_per_liter", 0)
                    )
                    runOnUiThread { isProcessing = false; scanResult = vr; statusMessage = "분석 완료 · AI 사진 판독 ✨" }
                } else runOnUiThread { fallbackToManual(local, if (code == 429) "오늘 AI 사용량 초과" else "판독 서버 오류($code)") }
            } catch (e: Exception) { runOnUiThread { fallbackToManual(local, "판독 실패(${e.javaClass.simpleName})") } }
        }.start()
    }

    // [인식 실패 = 기능 실패 방지] AI·OCR이 못 읽어도 확인화면은 반드시 띄운다.
    //  로컬 OCR 값이 있으면 그걸 채워주고, 없으면 빈 폼 → 기사가 금액만 쳐 넣으면 바로 저장된다.
    //  (예전엔 "분석 실패 - 다시 촬영해주세요"만 뜨고 끝나서, 못 읽으면 아무것도 못 하던 상태였음)
    private fun fallbackToManual(local: ReceiptOcrService.ReceiptResult?, reason: String) {
        isProcessing = false
        scanResult = local ?: ReceiptOcrService.ReceiptResult(
            type = when (preset) { "가스", "전기" -> ReceiptOcrService.ReceiptType.LPG; else -> ReceiptOcrService.ReceiptType.UNKNOWN },
            typeName = when (preset) { "가스" -> "LPG"; "전기" -> "전기충전"; else -> "기타" },
            amount = 0, time = "", date = "", memo = "", rawText = "(자동 판독 실패 — 직접 입력)",
            liters = 0f, pricePerLiter = 0
        )
        statusMessage = "⚠️ $reason — 금액을 직접 입력해 주세요"
    }

    // [AI 연동 1호] 로컬 OCR 원문을 서버 Claude가 교차검증(단가×리터≈금액)·구조화 → 값 보정.
    //  네트워크/서버 실패 시 조용히 무시(로컬 파싱 그대로) — 폴백 안전.
    private fun aiRefine(local: ReceiptOcrService.ReceiptResult) {
        if (local.rawText.isBlank()) return
        statusMessage = "AI 정밀 확인 중.. ✨"
        Thread {
            try {
                val json = JSONObject().apply { put("raw_text", local.rawText.take(3000)) }
                val conn = (URL("$SERVER_URL/api/ai/receipt-parse").openConnection().apply {
                    com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                } as HttpURLConnection).apply {
                    requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    doOutput = true; connectTimeout = 12000; readTimeout = 20000
                }
                conn.outputStream.write(json.toString().toByteArray(Charsets.UTF_8))
                val code = conn.responseCode
                val body = if (code in 200..299) conn.inputStream.bufferedReader(Charsets.UTF_8).readText() else ""
                conn.disconnect()
                if (code in 200..299 && body.isNotBlank()) {
                    val o = JSONObject(body)
                    val amt = o.optInt("amount", 0)
                    val lit = o.optDouble("liters", 0.0)
                    val ppl = o.optInt("price_per_liter", 0)
                    val date = o.optString("date", "")
                    runOnUiThread {
                        val cur = scanResult
                        if (cur != null && cur.rawText == local.rawText) {   // 그 사이 재촬영 안 했을 때만
                            scanResult = cur.copy(
                                amount = if (amt > 0) amt else cur.amount,
                                liters = if (lit > 0) lit.toFloat() else cur.liters,
                                pricePerLiter = if (ppl > 0) ppl else cur.pricePerLiter,
                                date = if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(date)) date else cur.date
                            )
                            statusMessage = "분석 완료 · AI 보정됨 ✨"
                        }
                    }
                } else runOnUiThread { if (scanResult != null) statusMessage = "분석 완료!" }
            } catch (e: Exception) { runOnUiThread { if (scanResult != null) statusMessage = "분석 완료!" } }
        }.start()
    }

    // [확인화면 편집] oAmt 등 오버라이드가 있으면 유저가 확인·수정한 값으로 저장 (음수/빈값 = OCR 원본 사용)
    private fun saveResult(result: ReceiptOcrService.ReceiptResult, oAmt: Int = -1, oLiters: Double = -1.0, oPpl: Int = -1, oDate: String = "", oExpType: String = "", oCat: String = "") {
        val prefs = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
        val userId = prefs.getString("user_id", null)

        Thread {
            var savedOk = false
            try {
                if (preset == "가스" || preset == "전기" || preset == "지출") {
                    // [v31] 원터치 지출 — 정식 expenses 경로(기록 캘린더에 반영)
                    // [v32] 일반 '지출'은 OCR 자동 분류한 카테고리로 저장(식비/세차/주차/정비/통행료/LPG…)
                    val cat = if (oCat.isNotBlank()) oCat else when (preset) {
                        "가스" -> "LPG"
                        "전기" -> "전기충전"
                        else -> when (result.type) {
                            ReceiptOcrService.ReceiptType.LPG -> "LPG"
                            ReceiptOcrService.ReceiptType.FOOD -> "식비"
                            ReceiptOcrService.ReceiptType.WASH -> "세차"
                            ReceiptOcrService.ReceiptType.PARKING -> "주차"
                            ReceiptOcrService.ReceiptType.REPAIR -> "정비"
                            ReceiptOcrService.ReceiptType.HIPASS -> "통행료"
                            else -> "기타"
                        }
                    }
                    val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA).format(java.util.Date())
                    // [v31] 영수증 OCR 날짜 사용. [확인화면] 유저 수정값 우선.
                    val expDate = if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(oDate)) oDate
                        else if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(result.date)) result.date else today
                    val memo = when (preset) { "가스" -> "가스(LPG) 영수증"; "전기" -> "전기충전 영수증"; else -> "${result.typeName} 영수증(자동분류)" }
                    val cuid = java.util.UUID.randomUUID().toString()   // 멱등키(온라인 POST=오프라인 큐 동일) → 재전송 중복 방지
                    val amtF = if (oAmt >= 0) oAmt else result.amount
                    val litersD = if (oLiters >= 0.0) oLiters else result.liters.toDouble()
                    val ppl = if (oPpl >= 0) oPpl else result.pricePerLiter
                    val expTypeF = if (oExpType.isNotBlank()) oExpType else "business"
                    val json = JSONObject().apply {
                        put("user_id", userId)
                        put("category", cat)
                        put("amount", amtF)
                        put("expense_type", expTypeF)
                        put("memo", memo)
                        if (litersD > 0) put("liters", litersD)
                        if (ppl > 0) put("price_per_liter", ppl)
                        put("expense_date", expDate)
                        put("client_uuid", cuid)
                    }
                    var ok = false
                    try {
                        val conn = (URL("$SERVER_URL/api/expenses").openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection).apply {
                            requestMethod = "POST"; setRequestProperty("Content-Type", "application/json; charset=utf-8"); doOutput = true; connectTimeout = 20000; readTimeout = 30000  // [v44] Render 콜드스타트(30~50s) 대응 — 예전 15s는 타임아웃 남발
                        }
                        conn.outputStream.write(json.toString().toByteArray(Charsets.UTF_8))
                        ok = conn.responseCode in 200..299
                        conn.disconnect()
                    } catch (e: Exception) { ok = false }
                    // [유실 방지] 전송 실패(오프라인 등) 시 로컬 큐에 저장 → 다음 실행 때 재전송(같은 uuid로 중복 없음).
                    if (!ok) { try { com.callradar.app.LocalTripDatabase.getInstance(this).savePendingExpense(userId, cat, amtF, expTypeF, memo, litersD, ppl, true, expDate, cuid) } catch (e: Exception) {} }
                    savedOk = ok
                } else {
                    val json = JSONObject().apply {
                        put("user_id", userId)
                        put("type", result.type.name)
                        put("type_name", result.typeName)
                        put("amount", result.amount)
                        put("receipt_date", result.date)
                        put("receipt_time", result.time)
                        put("memo", result.memo)
                        put("liters", result.liters)
                        put("price_per_liter", result.pricePerLiter)
                        put("distance", result.distance)
                        put("duration", result.duration)
                        put("raw_text", result.rawText.take(500))
                    }
                    val url = URL("$SERVER_URL/api/receipts")
                    val conn = url.openConnection().apply { com.callradar.app.Auth.tok?.let { _t -> if (_t.isNotBlank()) setRequestProperty("Authorization", "Bearer $_t") } } as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.doOutput = true
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.outputStream.write(json.toString().toByteArray())
                    savedOk = conn.responseCode in 200..299
                    Log.d("CallRadar", "영수증 전송: ${conn.responseCode}")
                    conn.disconnect()
                }
            } catch (e: Exception) {
                Log.e("CallRadar", "저장 실패: ${e.message}")
            }
            // [v44] 전송 완료까지 기다린 뒤 결과 안내 후 닫기 — 예전엔 전송을 백그라운드로 던지고 즉시 닫아
            //  콜드스타트(30~50s) 시 타임아웃→로컬큐로만 남고 기록에 안 떠 '저장 안 됨'처럼 보였음.
            val isExpense = (preset == "가스" || preset == "전기" || preset == "지출")
            runOnUiThread {
                if (isExpense) {
                    android.widget.Toast.makeText(this, if (savedOk) "지출 저장됨 ✓" else "오프라인 저장 — 연결되면 자동 전송돼요", android.widget.Toast.LENGTH_SHORT).show()
                }
                val intent = Intent().apply {
                    putExtra("type", result.type.name)
                    putExtra("typeName", result.typeName)
                    putExtra("amount", result.amount)
                    putExtra("time", result.time)
                    putExtra("date", result.date)
                    putExtra("memo", result.memo)
                }
                setResult(Activity.RESULT_OK, intent)
                finish()
            }
        }.start()
    }

    @Composable
    fun ReceiptScanScreen() {
        val bg = Color(0xFF0A0E1A)
        val card = Color(0xFF111827)
        val accent = Color(0xFFF59E0B)
        val green = Color(0xFF10B981)
        val red = Color(0xFFEF4444)
        val muted = Color(0xFF6B7280)

        Column(
            modifier = Modifier.fillMaxSize().background(bg).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("영수증 자동 입력", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = accent, modifier = Modifier.padding(top = 16.dp, bottom = 16.dp))
            Text(statusMessage, fontSize = 14.sp, color = muted, modifier = Modifier.padding(bottom = 16.dp))

            if (isProcessing) {
                CircularProgressIndicator(color = accent, modifier = Modifier.padding(16.dp))
                Text("OCR 분석 중..", color = muted, fontSize = 13.sp)
            }

            scanResult?.let { result ->
                // [확인화면 편집] 지출 프리셋은 저장 전 모든 항목 수정 가능 + 단가×충전량 교차검증
                val isExpensePreset = preset == "가스" || preset == "전기" || preset == "지출"
                val todayStr = remember { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA).format(java.util.Date()) }
                var eAmt by remember(result) { mutableStateOf(
                    if (result.amount > 0) result.amount.toString()
                    else if (result.pricePerLiter > 0 && result.liters > 0) (result.pricePerLiter * result.liters).toInt().toString()   // 금액 못 읽으면 단가×리터로 제안
                    else "") }
                var eLit by remember(result) { mutableStateOf(if (result.liters > 0) result.liters.toString() else "") }
                var ePpl by remember(result) { mutableStateOf(if (result.pricePerLiter > 0) result.pricePerLiter.toString() else "") }
                var eDate by remember(result) { mutableStateOf(if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(result.date)) result.date else todayStr) }
                var eBiz by remember(result) { mutableStateOf(true) }   // true=사업(경비) false=개인

                Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (result.type == ReceiptOcrService.ReceiptType.KAKAO_TAXI) {
                        KakaoTaxiResultCard(result, card, accent, green, red, muted)
                    } else if (isExpensePreset) {
                        EditableReceiptCard(result, eAmt, eLit, ePpl, eDate, eBiz,
                            { eAmt = it.filter { c -> c.isDigit() }.take(9) }, { eLit = it.filter { c -> c.isDigit() || c == '.' }.take(7) },
                            { ePpl = it.filter { c -> c.isDigit() }.take(6) }, { eDate = it.take(10) }, { eBiz = it },
                            card, accent, green, red, muted)
                    } else {
                        NormalReceiptCard(result, card, accent, green, red, muted)
                    }

                    Spacer(Modifier.height(12.dp))

                    val amtOk = !isExpensePreset || (eAmt.toIntOrNull() ?: 0) > 0
                    Button(
                        onClick = {
                            if (isExpensePreset) saveResult(result,
                                oAmt = eAmt.toIntOrNull() ?: 0,
                                oLiters = eLit.toDoubleOrNull() ?: -1.0,
                                oPpl = ePpl.toIntOrNull() ?: -1,
                                oDate = eDate,
                                oExpType = if (eBiz) "business" else "personal")
                            else saveResult(result)
                        },
                        enabled = amtOk,
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = accent, disabledContainerColor = card),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text(if (amtOk) "이대로 저장" else "금액을 입력하세요", color = if (amtOk) Color.Black else muted, fontWeight = FontWeight.Bold, fontSize = 16.sp) }

                    Spacer(Modifier.height(8.dp))

                    OutlinedButton(
                        onClick = { scanResult = null; statusMessage = "영수증을 촬영해주세요" },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)
                    ) { Text("다시 촬영", fontWeight = FontWeight.Bold) }
                }
            }

            if (!isProcessing && scanResult == null) {
                Spacer(Modifier.weight(1f))

                Button(
                    onClick = {
                        if (ContextCompat.checkSelfPermission(this@ReceiptScanActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                            openCamera()
                        else permissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = accent),
                    shape = RoundedCornerShape(14.dp)
                ) { Text("영수증 촬영하기", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 16.sp) }

                Spacer(Modifier.height(12.dp))

                OutlinedButton(
                    onClick = { galleryLauncher.launch("image/*") },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)
                ) { Text("갤러리에서 선택", fontWeight = FontWeight.Bold, fontSize = 15.sp) }

                Spacer(Modifier.height(20.dp))
            }
        }
    }

    @Composable
    fun KakaoTaxiResultCard(result: ReceiptOcrService.ReceiptResult, card: Color, accent: Color, green: Color, red: Color, muted: Color) {
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("🚖 카카오택시 정산", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(result.date, fontSize = 12.sp, color = muted)
                }

                Spacer(Modifier.height(16.dp))

                // 총 매출
                Text("총 매출", fontSize = 13.sp, color = muted)
                Text("${result.amount.formatAmount()}원", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = green)

                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = Color(0xFF1F2937))
                Spacer(Modifier.height(12.dp))

                // 콜 건수
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("총 콜 건수", fontSize = 14.sp, color = muted)
                    Text("${result.callCount}건", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = accent)
                }

                if (result.callCount > 0) {
                    val avgAmount = result.amount / result.callCount
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("콜당 평균", fontSize = 14.sp, color = muted)
                        Text("${avgAmount.formatAmount()}원", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }

                // 콜 상세
                if (result.callDetails.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = Color(0xFF1F2937))
                    Spacer(Modifier.height(8.dp))
                    Text("콜 상세", fontSize = 13.sp, color = muted, modifier = Modifier.padding(bottom = 8.dp))
                    result.callDetails.forEach { detail ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(detail.time, fontSize = 13.sp, color = Color(0xFF9CA3AF))
                            Text("${detail.amount.formatAmount()}원", fontSize = 13.sp, color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    // [확인화면 편집] 지출 영수증: OCR 결과를 전부 수정 가능한 폼으로. 단가×충전량≈금액 교차검증 경고 포함.
    @Composable
    fun EditableReceiptCard(
        result: ReceiptOcrService.ReceiptResult,
        eAmt: String, eLit: String, ePpl: String, eDate: String, eBiz: Boolean,
        onAmt: (String) -> Unit, onLit: (String) -> Unit, onPpl: (String) -> Unit, onDate: (String) -> Unit, onBiz: (Boolean) -> Unit,
        card: Color, accent: Color, green: Color, red: Color, muted: Color
    ) {
        val isGas = preset == "가스" || result.type == ReceiptOcrService.ReceiptType.LPG
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(getTypeEmoji(result.type) + " " + (if (preset == "가스") "가스(LPG)" else if (preset == "전기") "전기충전" else result.typeName), fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("읽은 값을 확인·수정하세요", fontSize = 11.sp, color = muted)
                }
                Spacer(Modifier.height(12.dp))

                OutlinedTextField(value = eAmt, onValueChange = onAmt, label = { Text("금액 (원)", color = muted) },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, color = green),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151)))

                if (isGas) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = eLit, onValueChange = onLit, label = { Text("충전량 (L)", color = muted) },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                            singleLine = true, modifier = Modifier.weight(1f),
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp, color = Color.White),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151)))
                        OutlinedTextField(value = ePpl, onValueChange = onPpl, label = { Text("단가 (원/L)", color = muted) },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                            singleLine = true, modifier = Modifier.weight(1f),
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp, color = Color.White),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151)))
                    }
                    // 교차검증: 단가×충전량 ≈ 금액 (±5% 넘게 어긋나면 경고 + 탭 한 번으로 보정)
                    val a = eAmt.toIntOrNull() ?: 0; val l = eLit.toDoubleOrNull() ?: 0.0; val p = ePpl.toIntOrNull() ?: 0
                    if (a > 0 && l > 0 && p > 0) {
                        val calc = (l * p).toInt()
                        val diffPct = if (calc > 0) kotlin.math.abs(a - calc) * 100.0 / calc else 0.0
                        Spacer(Modifier.height(6.dp))
                        if (diffPct > 5.0) {
                            Text("⚠️ 단가×충전량 = ${String.format("%,d", calc)}원 — 금액과 안 맞아요. 탭해서 ${String.format("%,d", calc)}원으로 바꾸기",
                                fontSize = 12.sp, color = accent, modifier = Modifier.clickable { onAmt(calc.toString()) }.padding(vertical = 2.dp))
                        } else {
                            Text("✓ 단가×충전량과 금액 일치", fontSize = 11.sp, color = green)
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = eDate, onValueChange = onDate, label = { Text("날짜 (yyyy-MM-dd)", color = muted) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = Color.White),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151)))

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("구분", fontSize = 13.sp, color = muted, modifier = Modifier.padding(end = 10.dp))
                    FilterChip(selected = eBiz, onClick = { onBiz(true) }, label = { Text("사업(경비)", fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent.copy(alpha = 0.25f), selectedLabelColor = accent))
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = !eBiz, onClick = { onBiz(false) }, label = { Text("개인", fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent.copy(alpha = 0.25f), selectedLabelColor = accent))
                }
            }
        }
    }

    @Composable
    fun NormalReceiptCard(result: ReceiptOcrService.ReceiptResult, card: Color, accent: Color, green: Color, red: Color, muted: Color) {
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = card), shape = RoundedCornerShape(16.dp)) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(getTypeEmoji(result.type) + " " + result.typeName, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(result.date, fontSize = 12.sp, color = muted)
                }
                Spacer(Modifier.height(12.dp))
                Text("${result.amount.formatAmount()}원", fontSize = 36.sp, fontWeight = FontWeight.Bold, color = if (result.type == ReceiptOcrService.ReceiptType.TMONEYGO) green else red)
                Spacer(Modifier.height(8.dp))
                if (result.time.isNotEmpty()) DetailRow("시간", result.time, muted)
                if (result.memo.isNotEmpty() && result.memo != "확인필요") DetailRow("내용", result.memo, muted)
                if (result.liters > 0) DetailRow("충전량", "${result.liters}L", muted)
                if (result.pricePerLiter > 0) DetailRow("단가", "${result.pricePerLiter}원/L", muted)
            }
        }
    }

    @Composable
    fun DetailRow(label: String, value: String, muted: Color) {
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 13.sp, color = muted)
            Text(value, fontSize = 13.sp, color = Color(0xFFE5E7EB))
        }
    }

    private fun getTypeEmoji(type: ReceiptOcrService.ReceiptType): String {
        return when (type) {
            ReceiptOcrService.ReceiptType.KAKAO_TAXI -> "🚖"
            ReceiptOcrService.ReceiptType.TMONEYGO  -> "🚖"
            ReceiptOcrService.ReceiptType.LPG       -> "⛽"
            ReceiptOcrService.ReceiptType.HIPASS    -> "🛣️"
            ReceiptOcrService.ReceiptType.FOOD      -> "🍱"
            ReceiptOcrService.ReceiptType.REPAIR    -> "🔧"
            ReceiptOcrService.ReceiptType.WASH      -> "🚿"
            ReceiptOcrService.ReceiptType.PARKING   -> "🅿️"
            ReceiptOcrService.ReceiptType.UNKNOWN   -> "📄"
        }
    }

    private fun Int.formatAmount(): String = String.format("%,d", this)
}