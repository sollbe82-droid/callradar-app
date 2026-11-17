package com.callradar.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.callradar.app.screen.AppTheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.io.FileOutputStream

/**
 * [v19] 기사 디지털 명함 v1 — 단골 확보용.
 *  편집(이름·차량·전화·슬로건·SNS) → vCard QR 생성 → 전체화면(손님용) → 이미지 공유.
 *  손님이 QR 찍으면 "연락처에 추가?" 팝업(원탭 저장). 데이터는 로컬 저장(서버 불필요).
 */
class NameCardActivity : ComponentActivity() {
    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, NameCardActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // [2026-09-02] 사용 계측. 이게 없어서 **인사이트가 60일 통계에 한 줄도 없었다** —
        //  안 쓰는 게 아니라 재고 있지 않았다. Activity 로 뜨는 화면은 MoreScreen 의
        //  open_feature 로그를 안 타므로 여기서 직접 찍어야 한다.
        try { com.callradar.app.Telemetry.log(this, "open_screen", "namecard") } catch (e: Exception) {}
        setContent { NameCardScreen { finish() } }
    }
}

private fun genQr(text: String, size: Int): Bitmap? {
    return try {
        val hints = hashMapOf(EncodeHintType.MARGIN to 4, EncodeHintType.CHARACTER_SET to "UTF-8")
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (x in 0 until size) for (y in 0 until size) bmp.setPixel(x, y, if (m.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        bmp
    } catch (e: Exception) { null }
}

// [유저요청②] 명함 다국어 — 외국인 손님(영어·중국어·일본어)에게 보여줄 문구 세트.
//  슬로건은 유저가 한국어로 쓴 것이라 그대로 번역 불가 → 언어별 검증된 기본 문구로 대체.
private data class CardL10n(
    val code: String, val chip: String,
    val driverTitle: String,          // 이름 뒤 직함
    val slogan: String,               // 언어별 기본 슬로건
    val qrHint: String,               // 카드 QR 안내
    val fsHint: String,               // 전체화면 QR 안내
    val phonePrefix: String,          // 전화 라벨
    val shareQr: String               // 공유 이미지 QR 안내
)
private val CARD_LANGS = listOf(
    CardL10n("ko", "한국어", "기사", "", "QR을 찍으면 예약·연락처 저장 페이지가 열려요", "📱 QR을 찍으면 제 연락처가 저장돼요", "📞", "QR 스캔 → 예약·연락처 저장 (앱 설치 불필요)"),
    CardL10n("en", "English", "Taxi Driver", "Safe & friendly ride. Call me anytime.", "Scan QR to book a ride or save my contact (no app needed)", "📱 Scan the QR to save my contact", "📞", "Scan QR → Book / Save contact (no app needed)"),
    CardL10n("zh", "中文", "出租车司机", "安全驾驶 · 热情服务 · 随时来电", "扫描二维码即可预约或保存联系方式(无需安装App)", "📱 扫码即可保存我的联系方式", "📞", "扫码 → 预约/保存联系方式 (无需App)"),
    CardL10n("ja", "日本語", "タクシー運転手", "安全運転・親切対応・いつでもお呼びください", "QRをスキャンすると予約・連絡先保存ページが開きます(アプリ不要)", "📱 QRをスキャンすると連絡先を保存できます", "📞", "QRスキャン → 予約/連絡先保存 (アプリ不要)")
)

// vCard 3.0 — 대부분의 폰 카메라/QR앱이 '연락처 추가'로 인식
private fun buildVCard(name: String, phone: String, slogan: String, url: String): String {
    val fn = if (name.isBlank()) "기사님" else "$name 기사"
    val sb = StringBuilder("BEGIN:VCARD\nVERSION:3.0\n")
    sb.append("FN:").append(fn).append("\n")
    sb.append("N:").append(name).append(";;;;\n")
    sb.append("ORG:콜레이더 택시\n")
    sb.append("TITLE:택시 기사\n")
    if (phone.isNotBlank()) sb.append("TEL;TYPE=CELL:").append(phone).append("\n")
    if (slogan.isNotBlank()) sb.append("NOTE:").append(slogan).append("\n")
    if (url.isNotBlank()) sb.append("URL:").append(url).append("\n")
    sb.append("END:VCARD")
    return sb.toString()
}

@Composable
private fun NameCardScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = ctx.getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE)
    val accent = Color(0xFFF59E0B); val muted = Color(0xFF9CA3AF)

    var name by remember { mutableStateOf(prefs.getString("card_name", prefs.getString("nickname", "") ?: "") ?: "") }
    var car by remember { mutableStateOf(prefs.getString("card_car", prefs.getString("car_number", "") ?: "") ?: "") }
    var phone by remember { mutableStateOf(prefs.getString("card_phone", "") ?: "") }
    var slogan by remember { mutableStateOf(prefs.getString("card_slogan", "안전운행 · 친절 · 언제든 다시 불러주세요") ?: "") }
    var kakao by remember { mutableStateOf(prefs.getString("card_kakao", "") ?: "") }
    var insta by remember { mutableStateOf(prefs.getString("card_insta", "") ?: "") }
    var wechat by remember { mutableStateOf(prefs.getString("card_wechat", "") ?: "") }
    // [유저요청④] 라인(일본·동남아)·와츠앱(글로벌) 추가
    var lineId by remember { mutableStateOf(prefs.getString("card_line", "") ?: "") }
    var whatsapp by remember { mutableStateOf(prefs.getString("card_wa", "") ?: "") }
    // [유저요청②] 명함 언어 (ko/en/zh/ja)
    var lang by remember { mutableStateOf(prefs.getString("card_lang", "ko") ?: "ko") }
    // [명함 호출 2026-11-17] 손님 페이지가 보여줄 것들.
    //  car 는 예전부터 '차량번호'였다(=번호판). 차종은 따로 받는다 —
    //  손님이 길에서 기다릴 때 필요한 건 번호판과 '무슨 차가 오는지' 둘 다다.
    var carModel by remember { mutableStateOf(prefs.getString("card_model", "") ?: "") }
    var payMethods by remember { mutableStateOf(prefs.getString("card_pay", "카드·현금") ?: "") }
    var cardToken by remember { mutableStateOf(prefs.getString("card_token", "") ?: "") }
    // [대표 요청 2026-11-17] 명함에 기사 사진.
    //  파일 저장소를 두지 않는다 — 256px 썸네일은 20KB 안팎이라 data URI 로 들고 다니는 게 싸다.
    //  폰에도 같은 문자열을 두고(prefs), 서버에는 명함과 함께 올린다.
    var photo by remember { mutableStateOf(prefs.getString("card_photo", "") ?: "") }
    // 저장을 눌렀을 때만 올린다. 사진을 안 고치면 서버의 기존 사진을 건드리지 않는다.
    var photoDirty by remember { mutableStateOf(false) }
    val L = CARD_LANGS.firstOrNull { it.code == lang } ?: CARD_LANGS[0]
    val dispName = if (name.isBlank()) "기사님" else (if (lang == "ko") "$name 기사" else "$name · ${L.driverTitle}")
    val dispSlogan = if (lang == "ko" || L.slogan.isBlank()) slogan else L.slogan
    var edit by remember { mutableStateOf(name.isBlank()) }
    var fullscreen by remember { mutableStateOf(false) }

    // [명함 호출 2026-11-17] 명함을 서버에 올린다.
    //  왜: 손님이 링크를 눌렀을 때 페이지가 기사를 보여주려면 서버가 알아야 한다.
    //   예전엔 이름과 전화번호만 링크 쿼리에 실려 갔고, 차종·번호판·결제수단은 폰 안에만 있었다.
    //  돌려받는 card_token 이 새 QR 주소가 된다. 전화번호를 주소에 싣지 않으려는 것 —
    //   user_id 는 순차라서 그대로 열어주면 1번부터 훑어 기사 연락처를 긁을 수 있다.
    fun uploadCard() {
        val nm = name; val cm = carModel; val pl = car; val ph = phone; val sl = slogan; val pay = payMethods
        val pic = if (photoDirty) photo else null   // null 이면 서버가 기존 사진을 그대로 둔다
        Thread {
            try {
                val j = org.json.JSONObject().apply {
                    put("name", nm); put("car", cm); put("plate", pl)
                    put("phone", ph); put("slogan", sl); put("pay_methods", pay)
                    if (pic != null) put("photo", pic)   // 빈 문자열이면 서버가 사진을 지운다
                }
                val conn = (java.net.URL("${com.callradar.app.Endpoint.base}/api/driver-card").openConnection()
                    .apply { com.callradar.app.Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") } } as java.net.HttpURLConnection)
                    .apply { requestMethod = "POST"; setRequestProperty("Content-Type", "application/json"); doOutput = true; connectTimeout = 8000; readTimeout = 15000 }
                conn.outputStream.use { it.write(j.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode in 200..299) {
                    val r = org.json.JSONObject(conn.inputStream.bufferedReader().readText())
                    val tk = r.optString("card_token", "")
                    if (tk.isNotBlank() && tk != cardToken) {
                        prefs.edit().putString("card_token", tk).apply()
                        android.os.Handler(android.os.Looper.getMainLooper()).post { cardToken = tk }
                    }
                }
            } catch (e: Exception) {
                // 실패해도 명함은 폰 안에 남는다. 다음 저장 때 다시 올라간다.
            }
        }.start()
    }

    fun save() {
        prefs.edit().putString("card_name", name).putString("card_car", car).putString("card_phone", phone)
            .putString("card_slogan", slogan).putString("card_kakao", kakao).putString("card_insta", insta).putString("card_wechat", wechat)
            .putString("card_line", lineId).putString("card_wa", whatsapp).putString("card_lang", lang)
            .putString("card_model", carModel).putString("card_pay", payMethods)
            .putString("card_photo", photo).apply()
        uploadCard()
        photoDirty = false
    }

    fun openUrl(u: String) { try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) } catch (e: Exception) {} }

    /* [사진] 갤러리에서 한 장 고르면 256px 정사각으로 줄여 base64 로 들고 있는다.
     *  원본을 그대로 쓰면 수 MB 다 — 명함에 쓰는 건 58dp 짜리 동그라미 하나다.
     *  큰 쪽을 잘라 정사각으로 만든다(얼굴은 보통 가운데 있다). */
    val pickPhoto = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        Thread {
            try {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
                var sample = 1
                while (longEdge / sample > 1024) sample *= 2
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val src = ctx.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
                if (src == null) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(ctx, "사진을 불러오지 못했어요", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }
                val side = minOf(src.width, src.height)
                val cropped = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
                val small = Bitmap.createScaledBitmap(cropped, 256, 256, true)
                val bos = java.io.ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                val b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    photo = "data:image/jpeg;base64,$b64"
                    photoDirty = true
                }
            } catch (e: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(ctx, "사진이 너무 커요 · 다른 사진으로 해주세요", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    // 폰에 들고 있는 base64 를 그려 보여주려면 한 번 디코드해야 한다.
    val photoBmp = remember(photo) {
        if (photo.isBlank()) null
        else try {
            val raw = android.util.Base64.decode(photo.substringAfter("base64,"), android.util.Base64.DEFAULT)
            android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
        } catch (e: Throwable) { null }
    }

    /* [대표 요청 2026-11-17] "고객한테 전화번호를 받아서 발송 확인을 누르면 내 명함과 링크가 가는 거지."
     *  문자는 **폰의 문자 앱으로** 보낸다. 서버가 쏘지 않는다.
     *   · 손님 번호가 서버에 안 쌓인다 — 방금 호출 좌표 수명을 줄여놨는데 번호를 쌓으면 거꾸로 간다.
     *   · SEND_SMS 권한이 필요 없다(그 권한은 플레이 심사에서 까다롭게 보는 축이다).
     *   · 발신번호 사전등록·중계사 계약·건당 요금도 없다. 기사 요금제로 나간다.
     *  기사는 문자 앱에서 전송만 누르면 된다. */
    fun sendCardSms(to: String, link: String) {
        val num = to.filter { it.isDigit() }
        if (num.isBlank()) return
        val body = buildString {
            append(if (name.isBlank()) "택시 기사" else "$name 기사")
            if (car.isNotBlank()) append(" ($car)")
            append("입니다.\n")
            if (phone.isNotBlank()) append("전화 $phone\n")
            if (link.isNotBlank()) append("\n택시가 필요하시면 여기서 부르세요:\n$link")
        }
        try {
            ctx.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$num")).apply {
                putExtra("sms_body", body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            android.widget.Toast.makeText(ctx, "문자 앱을 열 수 없어요", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // [v20] QR = 무설치 예약 링크 (스캔→그 기사 예약페이지). userId 없으면 vCard 폴백.
    val myUserId = prefs.getString("user_id", "") ?: ""
    //  토큰이 있으면 짧은 토큰 주소를 쓴다(전화번호가 주소에 안 실린다).
    //  아직 못 받았으면 예전 형식으로 — 저장 한 번이면 토큰이 생긴다.
    val bookingUrl = when {
        cardToken.isNotBlank() -> "${com.callradar.app.Endpoint.base}/book/c/$cardToken"
        myUserId.isNotBlank() -> "${com.callradar.app.Endpoint.base}/book/$myUserId?name=" + java.net.URLEncoder.encode(name.ifBlank { "기사" }, "UTF-8") + (if (phone.isNotBlank()) "&tel=" + java.net.URLEncoder.encode(phone, "UTF-8") else "")
        else -> ""
    }
    val vcard = buildVCard(name, phone, slogan, kakao.ifBlank { insta })
    val qrText = if (bookingUrl.isNotBlank()) bookingUrl else vcard
    val qr = remember(qrText) { genQr(qrText, 640) }

    // 명함을 한 장 이미지로 렌더 → 공유
    fun shareCard() {
        try {
            val w = 720; val h = 1000
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp); c.drawColor(android.graphics.Color.WHITE)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.color = android.graphics.Color.parseColor("#F59E0B"); c.drawRect(0f, 0f, w.toFloat(), 12f, p)
            p.color = android.graphics.Color.parseColor("#111827"); p.textAlign = Paint.Align.CENTER
            p.textSize = 54f; p.isFakeBoldText = true; c.drawText(dispName, w / 2f, 110f, p)
            p.textSize = 30f; p.isFakeBoldText = false; p.color = android.graphics.Color.parseColor("#6B7280")
            if (car.isNotBlank()) c.drawText(car, w / 2f, 160f, p)
            p.textSize = 28f; p.color = android.graphics.Color.parseColor("#F59E0B")
            c.drawText(dispSlogan.take(28), w / 2f, 220f, p)
            // [v21] 640->460 nearest 축소는 QR 모듈을 깨뜨려 스캔이 안 됐다. 그 크기로 새로 그린다.
            run { val qs = 460; val left = (w - qs) / 2
                val qb = genQr(qrText, qs) ?: qr
                p.color = android.graphics.Color.WHITE; c.drawRect(left - 16f, 280f - 16f, (left + qs) + 16f, (280f + qs) + 16f, p)
                qb?.let { c.drawBitmap(it, left.toFloat(), 280f, null) } }
            p.textSize = 26f; p.color = android.graphics.Color.parseColor("#111827")
            c.drawText(L.shareQr, w / 2f, 810f, p)
            if (phone.isNotBlank()) { p.textSize = 30f; p.isFakeBoldText = true; c.drawText("📞 $phone", w / 2f, 870f, p) }
            p.textSize = 22f; p.isFakeBoldText = false; p.color = android.graphics.Color.parseColor("#9CA3AF")
            p.color = android.graphics.Color.parseColor("#F59E0B"); p.isFakeBoldText = true; p.textSize = 30f
            c.drawText("🚕 콜레이더 · CallRadar", w / 2f, 950f, p)
            val dir = File(ctx.cacheDir, "shares").apply { mkdirs() }
            val f = File(dir, "namecard_${System.currentTimeMillis()}.png")
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
            val share = Intent(Intent.ACTION_SEND).apply { type = "image/png"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            ctx.startActivity(Intent.createChooser(share, "명함 공유").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {}
    }

    // 전체화면 QR (손님에게 보여주기)
    if (fullscreen) {
        Column(Modifier.fillMaxSize().background(Color.White).clickable { fullscreen = false }.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(dispName, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color(0xFF111827))
            Spacer(Modifier.height(6.dp))
            Text(dispSlogan, fontSize = 16.sp, color = accent, textAlign = TextAlign.Center)
            Spacer(Modifier.height(20.dp))
            qr?.let { Image(it.asImageBitmap(), contentDescription = "QR", modifier = Modifier.size(300.dp)) }
            Spacer(Modifier.height(20.dp))
            Text(L.fsHint, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF111827))
            if (phone.isNotBlank()) { Spacer(Modifier.height(8.dp)); Text("📞 $phone", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color(0xFF111827)) }
            Spacer(Modifier.height(24.dp)); Text("(화면을 누르면 닫혀요)", fontSize = 12.sp, color = muted)
        }
        return
    }

    Column(Modifier.fillMaxSize().background(AppTheme.bg).verticalScroll(rememberScrollState()).padding(16.dp)) {
        Spacer(Modifier.height(24.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("📇 기사 명함", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = accent, modifier = Modifier.weight(1f))
            TextButton(onClick = onClose) { Text("닫기", color = muted) }
        }
        Text("단골·공항·외국인 손님이 다시 불러주도록 내 명함을 만들어 QR로 건네세요.", fontSize = 12.sp, color = muted, modifier = Modifier.padding(vertical = 6.dp))

        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = edit, onClick = { edit = true }, label = { Text("✏️ 편집") }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
            FilterChip(selected = !edit, onClick = { save(); edit = false }, label = { Text("👤 명함 보기") }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
        }

        if (edit) {
            @Composable fun field(label: String, value: String, onV: (String) -> Unit, hint: String = "") {
                OutlinedTextField(value = value, onValueChange = onV, label = { Text(label, color = muted) }, placeholder = { if (hint.isNotBlank()) Text(hint, color = Color(0xFF4B5563), fontSize = 12.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text))
            }
            // 사진은 선택이다. 안 넣으면 명함에 성(姓) 한 글자가 들어간 배지가 나온다.
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(64.dp).background(AppTheme.surface2, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                    if (photoBmp != null) Image(photoBmp.asImageBitmap(), contentDescription = "기사 사진", modifier = Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                    else Text(if (name.isBlank()) "사진" else name.take(1), color = muted, fontSize = if (name.isBlank()) 12.sp else 24.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("기사 사진 (선택)", color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text("손님이 명함 링크를 열면 여기 사진이 보여요", color = muted, fontSize = 11.sp)
                }
                TextButton(onClick = { pickPhoto.launch("image/*") }) { Text(if (photo.isBlank()) "고르기" else "바꾸기", color = accent, fontSize = 13.sp) }
                if (photo.isNotBlank()) TextButton(onClick = { photo = ""; photoDirty = true }) { Text("지우기", color = muted, fontSize = 13.sp) }
            }
            field("이름/닉네임", name, { name = it })
            field("차량번호", car, { car = it }, "서울 12가 3456")
            field("차종·색", carModel, { carModel = it }, "K5 하이브리드 흰색")
            field("전화번호", phone, { phone = it.filter { c -> c.isDigit() || c == '-' } }, "010-1234-5678")
            field("결제수단", payMethods, { payMethods = it }, "카드·현금·카카오페이")
            field("한 줄 슬로건/명언", slogan, { slogan = it }, "안전운행 · 친절 보장")
            field("카카오채널/오픈챗 링크", kakao, { kakao = it }, "https://pf.kakao.com/...")
            field("인스타그램(링크/아이디)", insta, { insta = it }, "https://instagram.com/...")
            field("위챗 ID(중국 손님용)", wechat, { wechat = it })
            field("라인 ID/링크(일본 손님용)", lineId, { lineId = it }, "https://line.me/ti/p/... 또는 ID")
            field("와츠앱 번호(외국 손님용)", whatsapp, { whatsapp = it.filter { c -> c.isDigit() || c == '+' } }, "+821012345678")
            Button(onClick = { save(); edit = false }, modifier = Modifier.fillMaxWidth().height(50.dp).padding(top = 8.dp), colors = ButtonDefaults.buttonColors(containerColor = accent), shape = RoundedCornerShape(12.dp)) {
                Text("저장하고 명함 보기", color = Color.Black, fontWeight = FontWeight.Bold)
            }
        } else {
            // [유저요청②] 언어 선택 칩 — 외국인 손님에게 보여줄 때 탭 한 번으로 전환
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CARD_LANGS.forEach { l ->
                    FilterChip(selected = lang == l.code, onClick = { lang = l.code; prefs.edit().putString("card_lang", l.code).apply() }, label = { Text(l.chip, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent, selectedLabelColor = Color.Black, containerColor = AppTheme.surface2, labelColor = muted))
                }
            }
            // 명함 미리보기 카드
            Card(Modifier.fillMaxWidth().padding(vertical = 8.dp), colors = CardDefaults.cardColors(containerColor = AppTheme.card), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (photoBmp != null) {
                        Image(photoBmp.asImageBitmap(), contentDescription = "기사 사진",
                            modifier = Modifier.size(84.dp).clip(RoundedCornerShape(20.dp)),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                        Spacer(Modifier.height(10.dp))
                    }
                    Text(dispName, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = AppTheme.text)
                    if (car.isNotBlank()) { Spacer(Modifier.height(2.dp)); Text(car, fontSize = 14.sp, color = muted) }
                    Spacer(Modifier.height(6.dp)); Text(dispSlogan, fontSize = 14.sp, color = accent, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(16.dp))
                    qr?.let { Box(Modifier.background(Color.White, RoundedCornerShape(10.dp)).padding(10.dp)) { Image(it.asImageBitmap(), contentDescription = "QR", modifier = Modifier.size(200.dp)) } }
                    Spacer(Modifier.height(8.dp)); Text(L.qrHint, fontSize = 12.sp, color = muted, textAlign = TextAlign.Center)
                    if (phone.isNotBlank()) { Spacer(Modifier.height(4.dp)); Text("📞 $phone", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = AppTheme.text) }
                }
            }
            /* [대표 요청] 손님 번호를 받아 명함 링크를 문자로.
             *  QR 은 손님이 카메라를 켜고 맞춰야 한다 — 밤에, 비 올 때, 손이 바쁠 때 잘 안 된다.
             *  번호만 받아 적으면 손님 폰에 링크가 남는다. 다음에 부를 때 그게 명함이다. */
            var smsTo by remember { mutableStateOf("") }
            Card(Modifier.fillMaxWidth().padding(bottom = 8.dp), colors = CardDefaults.cardColors(containerColor = AppTheme.surface2), shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Text("손님에게 문자로 보내기", color = AppTheme.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text("번호를 적고 누르면 문자 앱이 열려요. 전송만 누르면 됩니다.", color = muted, fontSize = 11.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = smsTo,
                            onValueChange = { smsTo = it.filter { c -> c.isDigit() || c == '-' }.take(13) },
                            placeholder = { Text("010-0000-0000", color = Color(0xFF4B5563), fontSize = 13.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Phone),
                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Color(0xFF374151), focusedTextColor = AppTheme.text, unfocusedTextColor = AppTheme.text)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { sendCardSms(smsTo, bookingUrl); smsTo = "" },
                            enabled = smsTo.filter { it.isDigit() }.length >= 10,
                            colors = ButtonDefaults.buttonColors(containerColor = accent),
                            shape = RoundedCornerShape(12.dp)
                        ) { Text("보내기", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 14.sp) }
                    }
                }
            }
            // SNS 원탭 버튼 (있는 것만) — [유저요청④] 라인·와츠앱 포함
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (phone.isNotBlank()) OutlinedButton(onClick = { openUrl("tel:$phone") }, modifier = Modifier.weight(1f)) { Text("📞 전화", color = accent) }
                if (kakao.isNotBlank()) OutlinedButton(onClick = { openUrl(kakao) }, modifier = Modifier.weight(1f)) { Text("💬 카톡", color = accent) }
            }
            if (insta.isNotBlank() || wechat.isNotBlank()) {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (insta.isNotBlank()) OutlinedButton(onClick = { openUrl(if (insta.startsWith("http")) insta else "https://instagram.com/${insta.trimStart('@')}") }, modifier = Modifier.weight(1f)) { Text("📷 인스타", color = accent) }
                    if (wechat.isNotBlank()) OutlinedButton(onClick = { }, modifier = Modifier.weight(1f)) { Text("위챗: $wechat", color = accent, fontSize = 12.sp) }
                }
            }
            if (lineId.isNotBlank() || whatsapp.isNotBlank()) {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (lineId.isNotBlank()) OutlinedButton(onClick = { openUrl(if (lineId.startsWith("http")) lineId else "https://line.me/ti/p/~${lineId.trim()}") }, modifier = Modifier.weight(1f)) { Text("🟢 라인", color = accent) }
                    if (whatsapp.isNotBlank()) OutlinedButton(onClick = { openUrl("https://wa.me/${whatsapp.trim().removePrefix("+")}") }, modifier = Modifier.weight(1f)) { Text("📲 와츠앱", color = accent) }
                }
            }
            Spacer(Modifier.height(12.dp))
            Button(onClick = { fullscreen = true }, modifier = Modifier.fillMaxWidth().height(52.dp), colors = ButtonDefaults.buttonColors(containerColor = accent), shape = RoundedCornerShape(12.dp)) {
                Text("🔍 손님에게 QR 크게 보여주기", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { shareCard() }, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp)) {
                Text("📤 명함 이미지로 공유(카톡·문자)", color = accent, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            // [v20] 담백한 1인칭 홍보 문구 + 예약링크 → 공유시트(카톡·당근·카페). AI 티 안 나게, 편집은 공유앱에서.
            OutlinedButton(onClick = {
                val txt = buildString {
                    append(if (name.isBlank()) "안녕하세요, 안전운행 기사입니다." else "안녕하세요, ${name} 기사입니다.")
                    if (slogan.isNotBlank()) { append("\n"); append(slogan) }
                    append("\n\n공항 가실 때, 장거리, 늦은 밤 귀가까지 편하게 불러주세요. 시간 맞춰 안전하게 모시겠습니다.")
                    if (bookingUrl.isNotBlank()) { append("\n\n📅 예약은 앱 설치 없이 1분이면 돼요 (다음엔 정보가 기억됩니다)\n"); append(bookingUrl) }
                    if (phone.isNotBlank()) { append("\n☎ 문의·예약: ${phone}") }
                    append("\n\n믿고 불러주시면 정성껏 모시겠습니다. 감사합니다 🙏")
                }
                try { val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager; cm.setPrimaryClip(android.content.ClipData.newPlainText("홍보문구", txt)); android.widget.Toast.makeText(ctx, "홍보 문구 복사됨! 카톡·당근에 붙여넣기(길게 눌러 붙여넣기) 하세요", android.widget.Toast.LENGTH_LONG).show() } catch (e: Exception) {}
                try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, txt) }, "홍보 문구 공유").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) } catch (e: Exception) {}
            }, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp)) {
                Text("📢 홍보 문구 복사+공유(카톡·당근)", color = accent, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(40.dp))
    }
}
