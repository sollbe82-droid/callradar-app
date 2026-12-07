package com.callradar.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.callradar.app.screen.Config
import com.callradar.app.ui.theme.CallRadarTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * [v3.2] 전표 마감 — 미터기 전표 한 장으로 그날 요금을 복원한다.
 *
 * ─ 왜 만드나 ──────────────────────────────────────────────────────────
 *  화면 긁기(접근성)는 플랫폼이 숫자를 안 보여주면 거기서 끝난다.
 *  실측(대표 11/01): 우버 앱결제 13건이 전부 0원으로 마감됐다. 화면엔 "₩ 0"만 뜬다.
 *  미터기 전표는 우버가 못 막는다 — 미터기가 발급하는 종이라서.
 *  11/04·11/05 전표로 실전 검증했고, 두 장 모두 총합계까지 1원 오차 없이 맞았다.
 *
 * ─ 이 화면의 규칙: 보여주고, 확인받고, 쓴다 ───────────────────────────
 *  1단계 사진 → 서버가 판독 + **검산** → 바꿀 내역을 전부 보여준다 (아직 안 씀)
 *  2단계 기사가 보고 누르면 → 그때 쓴다
 *
 *  검산은 전표가 스스로 앞뒤가 맞는지 보는 것이다.
 *     각 섹션 행 합 == 소계,  소계 합 == 총합계
 *  하나라도 안 맞으면 사진이 잘렸거나 판독이 틀린 것이므로 결과를 버린다.
 *  (실제로 대표가 처음 보낸 사진은 위가 잘려 있었고 이 규칙이 잡아냈다.)
 *
 *  확정할 때 사진을 **다시 읽지 않는다.** 1단계에서 받은 판독 결과를 그대로 돌려보낸다.
 *  비전 판독은 매번 같은 답을 준다는 보장이 없어서, 다시 읽으면 기사가 본 것과
 *  실제로 쓰는 것이 달라질 수 있다. 그건 조용한 데이터 오염이다.
 */
class MeterReceiptActivity : ComponentActivity() {
    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, MeterReceiptActivity::class.java)
                .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { Telemetry.log(this, "open_screen", "meter_receipt") } catch (e: Exception) {}
        val userId = getSharedPreferences("callradar_prefs", Context.MODE_PRIVATE).getString("user_id", "") ?: ""
        setContent { MeterReceiptScreen(userId) { finish() } }
    }
}

private data class PlanRow(
    val tripId: Int, val time: String, val platform: String, val route: String,
    val before: Int, val after: Int, val toll: Int, val flags: List<String>, val rows: String,
    /* [2026-11-28] 서버가 skip=true 로 준 건은 **계획에 보이되 쓰지 않는다**
     *  (기사가 직접 넣어둔 호출료·통행료를 덮지 않기 위해서다).
     *  여태 이 값을 안 읽어서 버튼이 "이대로 23건 기록하기" 라고 했는데
     *  실제로 바뀌는 건 20건이었다. 숫자가 틀리면 그 화면 전체를 못 믿게 된다. */
    val skip: Boolean = false,
    /* ★★ [2026-11-30 대표 지적] "앱이 프로모션이나 미션 호출료를 여기서 잡아줘야 할 것 같은데"
     *  "터치해서 입력하기가 있어야겠지?"
     *
     *  전표가 말하는 금액과 지금 앱 합계를 **숫자로** 들고 있어야 기사가 직접 분류할 수 있다.
     *  여태는 문자열("13:36 18,500원")뿐이라 차액을 계산할 수도, 보여줄 수도 없었다. */
    val receiptAmount: Int = 0,
    val nowSum: Int = 0
)

private data class Parsed(
    val ok: Boolean,
    val businessDate: String,
    /* [2026-11-29] 'qr' = 전자영수증 글자를 그대로 읽음 / 'photo' = 사진 판독.
     *  기사가 어느 길로 읽혔는지 알아야, 숫자가 이상할 때 사진 탓인지 가릴 수 있다. */
    val source: String = "photo",
    val docJson: String,          // 서버에 그대로 되돌려줄 판독 결과
    val problems: List<String>,   // 검산 실패 사유
    val plan: List<PlanRow>,
    val orphans: List<String>,    // 어느 운행에도 못 붙인 전표 줄
    val unmatched: List<String>   // 전표에 없는 운행(현금·집계시간 밖)
)

@Composable
private fun MeterReceiptScreen(userId: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("퇴근 전에 미터기에서 '당일상세거래내역'을 뽑아 찍어주세요.") }
    var parsed by remember { mutableStateOf<Parsed?>(null) }
    var done by remember { mutableStateOf<String?>(null) }

    /* ★★ [2026-11-29] **QR 이 보이면 주소를 읽는다.**
     *
     *  대표 설명: "미터기 내에서 전자영수증으로 뽑은 거야. 큐알로 열리는 거라."
     *  미터기가 QR 을 띄우고, 찍으면 웹페이지가 열린다. 우리는 그 **웹페이지를 다시
     *  사진으로 찍어** 판독하고 있었다 — 오독(80원, 12:07→12:87)과 잘림(430,200원 누락)이
     *  거기서 나왔다. 주소를 읽어 서버가 글자를 그대로 가져오면 둘 다 사라진다.
     *
     *  버튼은 늘리지 않는다. 지금처럼 찍으면 QR 이 있는지 먼저 보고,
     *  있으면 주소로, 없으면 사진으로 간다(종이 전표는 QR 이 없다).
     *  zxing 은 이미 들어 있다(명함 QR 만들기에 쓰고 있었다). */
    /* ★ [2026-12-08] 플레이 154 유일한 강제종료: 여기서 OutOfMemoryError(1명 3회).
     *  긴 전자영수증은 세로 수만 px 이라 w*h 정수배열이 수십~수백 MB 가 된다. 게다가 OOM 은 Exception 이 아니라
     *  아래 catch 에 안 걸려 앱이 통째로 죽었다. → 600만 화소를 넘으면 줄여서 읽고, Throwable 로 받는다.
     *  QR 은 크게 찍혀 있어 줄여도 읽힌다. 못 읽어도 null 이면 사진 판독으로 넘어간다(기능은 그대로). */
    fun findReceiptUrl(bmp0: android.graphics.Bitmap): String? = try {
        val bmp = if (bmp0.width.toLong() * bmp0.height > 6_000_000L) {
            val s = Math.sqrt(6_000_000.0 / (bmp0.width.toLong() * bmp0.height))
            android.graphics.Bitmap.createScaledBitmap(bmp0, (bmp0.width * s).toInt().coerceAtLeast(1), (bmp0.height * s).toInt().coerceAtLeast(1), true)
        } else bmp0
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val src = com.google.zxing.RGBLuminanceSource(w, h, px)
        val bin = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(src))
        val hints = mapOf(
            com.google.zxing.DecodeHintType.TRY_HARDER to true,
            com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE)
        )
        val txt = com.google.zxing.MultiFormatReader().decode(bin, hints).text?.trim()
        if (txt != null && txt.startsWith("https://") && txt.length in 20..500) txt else null
    } catch (e: Throwable) { null }

    /** 비트맵 하나 → 1600px/JPEG82 → base64. */
    fun encodeB64(bmp: android.graphics.Bitmap): String? = try {
        val lng = maxOf(bmp.width, bmp.height)
        val send = if (lng > 1600) {
            val s = 1600f / lng
            android.graphics.Bitmap.createScaledBitmap(bmp,
                (bmp.width * s).toInt().coerceAtLeast(1), (bmp.height * s).toInt().coerceAtLeast(1), true)
        } else bmp
        val bos = java.io.ByteArrayOutputStream()
        send.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bos)
        android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
    } catch (e: Throwable) { null }

    /* ★★ [2026-11-29] **긴 전표는 세로로 잘라 여러 장으로 보낸다.**
     *
     *  대표 지적: "종이를 찍는 게 아니라 전자영수증이야. 그림 파일로 저장해서 앱에 넣은 거야."
     *  맞다. 그래서 사진이 잘린 게 아니었다 — **우리가 줄여서 못 읽게 만든 것**이다.
     *
     *  여태 이 함수는 긴 변을 1600px 로 맞췄다. 전표는 세로로 길어서 긴 변이 세로다:
     *    688x3222(1:4.7) → 341x1600  … 가로 341px, 읽힌다
     *    688x6000(1:8.7) → 183x1600  … 가로 183px, **숫자가 뭉개진다**
     *  11/29 저녁 전표(우버 565,100원)가 그랬다. 검산은 "줄 합 134,900 vs 소계 565,100"
     *  이라고 정확히 말해줬는데, 원인은 사진이 아니라 리사이즈였다.
     *
     *  그래서 세로가 가로의 2.2배를 넘으면 **가로:세로 = 1:2 조각**으로 잘라 보낸다.
     *  조각은 긴 변이 작아 축소되지 않거나 덜 축소되므로 가로 해상도가 살아난다.
     *  경계에서 줄이 반 잘리는 걸 막으려고 12% 겹쳐 자르고, 겹쳐 나온 같은 줄은
     *  서버가 콜ID+시각+금액으로 거른다(mergeDocs).
     *
     *  조각은 최대 6장까지만 — 그 이상은 비전 호출이 길어져 기사가 기다린다. */
    fun toB64List(uri: Uri): List<String> = try {
        val bmp = ctx.contentResolver.openInputStream(uri).use { android.graphics.BitmapFactory.decodeStream(it) }
        if (bmp == null) emptyList()
        else if (bmp.height <= bmp.width * 2.2f) listOfNotNull(encodeB64(bmp))
        else {
            val pieceH = (bmp.width * 2.0f).toInt().coerceAtLeast(200)
            val step = (pieceH * 0.88f).toInt().coerceAtLeast(100)
            val out = ArrayList<String>()
            var y = 0
            while (y < bmp.height && out.size < 6) {
                val h = minOf(pieceH, bmp.height - y)
                if (h < 60) break
                val piece = android.graphics.Bitmap.createBitmap(bmp, 0, y, bmp.width, h)
                encodeB64(piece)?.let { out.add(it) }
                if (y + h >= bmp.height) break
                y += step
            }
            out
        }
    } catch (e: Exception) { emptyList() }

    fun post(body: JSONObject): JSONObject? = try {
        val conn = (URL("${Config.SERVER_URL}/api/receipt/meter").openConnection().apply {
            Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
        } as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true; connectTimeout = 15000; readTimeout = 120000
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val txt = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        if (txt.isBlank()) null else JSONObject(txt)
    } catch (e: Throwable) { null }

    fun parse(o: JSONObject): Parsed {
        val probs = mutableListOf<String>()
        o.optJSONObject("verify")?.optJSONArray("problems")?.let { a ->
            for (i in 0 until a.length()) probs.add(a.getJSONObject(i).optString("msg"))
        }
        val plan = mutableListOf<PlanRow>()
        o.optJSONArray("plan")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.getJSONObject(i)
                val b = p.optJSONObject("before"); val af = p.optJSONObject("after")
                val fl = mutableListOf<String>()
                p.optJSONArray("flags")?.let { f -> for (k in 0 until f.length()) fl.add(f.getString(k)) }
                val rowTxt = StringBuilder()
                p.optJSONArray("rows")?.let { r ->
                    for (k in 0 until r.length()) { if (k > 0) rowTxt.append(" + "); rowTxt.append(r.getString(k)) }
                }
                plan.add(PlanRow(
                    p.optInt("trip_id"), p.optString("time"), p.optString("platform"), p.optString("route"),
                    b?.optInt("fare") ?: 0, af?.optInt("fare") ?: 0, af?.optInt("toll") ?: 0, fl, rowTxt.toString(),
                    p.optBoolean("skip", false),
                    p.optInt("receipt_amount", 0), p.optInt("now_sum", 0)))
            }
        }
        val orph = mutableListOf<String>()
        o.optJSONArray("orphans")?.let { a ->
            for (i in 0 until a.length()) {
                val x = a.getJSONObject(i)
                orph.add("${x.optString("time")}  ${won(x.optInt("amount"))}  (${x.optString("section")})")
            }
        }
        val unm = mutableListOf<String>()
        o.optJSONArray("unmatched")?.let { a ->
            for (i in 0 until a.length()) {
                val x = a.getJSONObject(i)
                /* [2026-11-28] 전표 집계시간 **안**인데 전표에 없으면 미터기를 안 거친 것 =
                 *  현금이 가장 유력하다. 서버가 cash_candidate 로 표시해준다.
                 *  대표 지적: "우버 직접결제랑 현금결제는 입력이 하나라 구분이 안 된다."
                 *  앱 화면으로는 못 가리지만 전표는 가린다 — 섹션이 곧 결제수단이기 때문이다. */
                val cash = if (x.optBoolean("cash_candidate", false)) "  💵 현금으로 보임" else ""
                unm.add("${x.optString("time")}  ${x.optString("platform")}  ${won(x.optInt("fare"))}$cash")
            }
        }
        return Parsed(o.optBoolean("ok", false), o.optString("business_date", ""), o.optString("source", "photo"),
            o.optJSONObject("doc")?.toString() ?: "", probs, plan, orph, unm)
    }

    fun upload(uri: Uri) {
        busy = true; parsed = null; done = null; status = "전표를 읽는 중… (긴 전표는 1분쯤 걸려요)"
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                val bmp0 = try { ctx.contentResolver.openInputStream(uri).use { android.graphics.BitmapFactory.decodeStream(it) } } catch (e: Throwable) { null }
                val qr = bmp0?.let { findReceiptUrl(it) }
                val parts = toB64List(uri)
                if (parts.isEmpty() && qr == null) return@withContext null
                post(JSONObject().apply {
                    put("user_id", userId)
                    if (qr != null) put("receipt_url", qr)     // QR 이 있으면 글자로 읽는다
                    if (parts.isNotEmpty()) {
                        put("image_b64", parts[0])             // 옛 서버 호환 / QR 실패 시 폴백
                        put("images", org.json.JSONArray(parts))
                    }
                    put("media_type", "image/jpeg")
                })
            }
            busy = false
            if (out == null) { status = "서버에 연결하지 못했어요. 잠시 후 다시 해주세요."; return@launch }
            if (out.has("error") && !out.has("ok")) { status = "읽기 실패: ${out.optString("error")}"; return@launch }
            val p = parse(out)
            parsed = p
            status = when {
                !p.ok -> "전표가 앞뒤가 안 맞아요. 아래를 보고 다시 찍어주세요."
                p.plan.isEmpty() -> "${p.businessDate} — 고칠 게 없어요. 이미 다 맞게 들어가 있어요."
                else -> "${p.businessDate} — 바꿀 내역 ${p.plan.size}건이에요. 확인하고 눌러주세요."
            }
        }
    }

    /* ★★ [2026-11-30 대표 지적] "앱이 프로모션이나 미션 호출료를 여기서 잡아줘야 할 것 같은데"
     *  "1번째 예약이라 10,000원 더 넣어야 하는데 터치해서 입력하기가 있어야겠지?"
     *
     *  맞다. 여태 전표 대조는 **앱이 추정하거나 포기**했다. 기사가 "이건 예약콜 10,000원이야"
     *  라고 말할 자리가 없었다. 예약콜·미션 보상처럼 화면에서 못 읽는 항목은 기사만 안다.
     *  실측 11/30: 예약콜 10,000원이 통째로 비어 전표와 16,300원이 어긋났다.
     *
     *  차액 전액을 고른 항목 하나에 넣는다. 금액까지 쪼개 넣는 건 입력이 길어져서,
     *  제일 흔한 경우(차액 = 한 항목)를 한 번 눌러 끝내는 쪽을 택했다. */
    fun classify(row: PlanRow, kind: String, amount: Int, onDone: () -> Unit) {
        busy = true; status = "넣는 중…"
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val body = JSONObject().apply {
                        put("user_id", userId)
                        if (kind == "통행료") {
                            put("toll", amount)
                        } else {
                            /* 요금(fare)은 건드리지 않는다 — 미터기가 찍은 값이다.
                             *  추가로 받은 돈만 promo 에 넣고 무엇인지 이름을 남긴다. */
                            put("promo", amount); put("promo_type", kind)
                        }
                    }
                    val conn = (URL("${Config.SERVER_URL}/api/trips/${row.tripId}").openConnection().apply {
                        Auth.tok?.let { t -> if (t.isNotBlank()) setRequestProperty("Authorization", "Bearer $t") }
                    } as HttpURLConnection).apply {
                        requestMethod = "PUT"
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        doOutput = true; connectTimeout = 15000; readTimeout = 30000
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    conn.disconnect()
                    code in 200..299
                } catch (e: Exception) { false }
            }
            busy = false
            status = if (ok) "" else "넣기 실패 — 다시 시도해주세요."
            if (ok) { done = "${row.time} 에 ${kind} ${won(amount)} 넣었어요."; onDone() }
        }
    }

    /* 분류를 넣은 뒤 계획을 다시 받는다. **사진은 다시 읽지 않는다** —
     *  판독은 매번 같은 결과를 준다는 보장이 없고(그래서 apply 도 doc 을 되돌려 쓴다),
     *  여기서 다시 읽으면 기사가 보던 숫자가 눈앞에서 바뀔 수 있다. */
    fun refreshPlan() {
        val cur = parsed ?: return
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                post(JSONObject().apply {
                    put("user_id", userId); put("image_b64", "x")
                    put("doc", JSONObject(cur.docJson)); put("apply", false)
                    if (cur.businessDate.isNotBlank()) put("business_date", cur.businessDate)
                })
            }
            if (out != null) parsed = parse(out)
        }
    }

    fun apply() {
        val p = parsed ?: return
        busy = true; status = "기록하는 중…"
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                post(JSONObject().apply {
                    put("user_id", userId); put("image_b64", "x")   // doc 을 보내므로 사진은 다시 안 읽는다
                    put("doc", JSONObject(p.docJson)); put("apply", true)
                    if (p.businessDate.isNotBlank()) put("business_date", p.businessDate)
                })
            }
            busy = false
            if (out == null || !out.optBoolean("ok", false)) { status = "기록 실패 — 다시 시도해주세요."; return@launch }
            done = "${out.optInt("applied")}건 기록했어요."
            status = ""
            parsed = null
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u: Uri? -> if (u != null) upload(u) }
    var camUri by remember { mutableStateOf<Uri?>(null) }
    val camLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) camUri?.let { upload(it) } }
    fun launchCamera() {
        try {
            val dir = File(ctx.cacheDir, "camera").apply { mkdirs() }
            val f = File(dir, "meter_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
            camUri = uri; camLauncher.launch(uri)
        } catch (e: Exception) { status = "카메라 실행 실패: ${e.message}" }
    }
    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { g ->
        if (g) launchCamera() else status = "카메라 권한이 필요해요"
    }

    CallRadarTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("전표로 하루 마감", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("닫기") }
                }
                Spacer(Modifier.height(4.dp))
                Text("우버 앱결제처럼 화면에 금액이 안 뜨는 운행도 전표에는 남아요. " +
                     "전표 한 장이면 그날 요금·포인트가 한 번에 채워져요.",
                    fontSize = 13.sp, color = Color.Gray)

                Spacer(Modifier.height(16.dp))
                Row {
                    Button(onClick = {
                        val ok = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CAMERA) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (ok) launchCamera() else camPerm.launch(android.Manifest.permission.CAMERA)
                    }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("📷  전표 찍기") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = { picker.launch("image/*") }, enabled = !busy,
                        modifier = Modifier.weight(1f)) { Text("🖼  사진에서") }
                }

                if (busy) { Spacer(Modifier.height(16.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }

                if (status.isNotBlank()) {
                    Spacer(Modifier.height(16.dp))
                    Text(status, fontSize = 14.sp)
                }
                parsed?.let { pp ->
                    if (pp.source == "qr") {
                        Spacer(Modifier.height(10.dp))
                        Text("\uD83D\uDD17 전자영수증을 글자 그대로 읽었어요 — 사진 오독이 없습니다.",
                            fontSize = 12.sp, color = Color(0xFF34D399))
                    }
                }
                /* ★★ [2026-11-29 대표 지적] "화면이 너무 흐려."
                 *  밝은 카드(연두·연분홍) 위에 **다크 테마의 흰 글자**가 그대로 얹혀 있었다.
                 *  배경이 밝으니 글자가 묻혀서 거의 안 보였다.
                 *  밝은 배경을 쓰는 카드는 글자색을 반드시 명시한다. */
                done?.let {
                    Spacer(Modifier.height(16.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF14532D))) {
                        Text("✅  $it", Modifier.padding(14.dp), fontSize = 15.sp,
                            fontWeight = FontWeight.Bold, color = Color(0xFFD1FAE5))
                    }
                }

                val p = parsed
                if (p != null && !p.ok) {
                    Spacer(Modifier.height(12.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF7F1D1D))) {
                        Column(Modifier.padding(14.dp)) {
                            Text("검산에 걸렸어요", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                            Spacer(Modifier.height(6.dp))
                            p.problems.forEach { Text("· $it", fontSize = 13.sp, color = Color(0xFFFECACA)) }
                            Spacer(Modifier.height(8.dp))
                            Text("대부분 전표 위아래가 잘려서예요. 총합계부터 마지막 줄까지 한 화면에 들어오게 찍어주세요.",
                                fontSize = 12.sp, color = Color(0xFFFCA5A5))
                        }
                    }
                }

                /* [2026-11-29] 통과했지만 알려둘 게 있는 경우(경고).
                 *  실측: 판독기가 한 줄을 80원 더 읽어도 나머지는 다 맞는다.
                 *  막지 않고 보여만 준다 — 기사가 보고 판단한다. */
                if (p != null && p.ok && p.problems.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF78350F))) {
                        Column(Modifier.padding(14.dp)) {
                            Text("\u26A0\uFE0F 한 가지 알려드려요", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                            Spacer(Modifier.height(6.dp))
                            p.problems.forEach { Text("· $it", fontSize = 13.sp, color = Color(0xFFFDE68A)) }
                        }
                    }
                }

                if (p != null && p.ok && p.plan.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    p.plan.forEach { r ->
                        Card(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                            Column(Modifier.padding(12.dp)) {
                                Text("${r.time}  ${r.platform}", fontSize = 13.sp, color = Color.Gray)
                                Text(r.route, fontSize = 13.sp)
                                Spacer(Modifier.height(4.dp))
                                /* skip 인 건은 화살표를 보여주지 않는다 — 안 바뀌는데 바뀌는 것처럼 읽힌다. */
                                if (r.skip) {
                                    Text("${won(r.before)}  (그대로 둡니다)", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.Gray)
                                } else {
                                    Text("${won(r.before)}  →  ${won(r.after)}" + if (r.toll > 0) "   (통행료 ${won(r.toll)} 별도)" else "",
                                        fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                }
                                Text("전표: ${r.rows}", fontSize = 12.sp, color = Color.Gray)
                                flagNote(r.flags)?.let {
                                    Spacer(Modifier.height(4.dp))
                                    Text("⚠ $it", fontSize = 12.sp, color = Color(0xFFB26A00))
                                }

                                /* ★★ [2026-11-30] 전표와 아직 안 맞는 금액을 기사가 직접 분류한다.
                                 *  앱이 못 읽는 항목(예약콜·미션 보상)은 기사만 안다 — 물어보는 게 맞다.
                                 *  맞아떨어지는 건에는 아무것도 띄우지 않는다. */
                                val diff = r.receiptAmount - r.nowSum
                                if (r.skip && diff > 0 && r.receiptAmount > 0) {
                                    Spacer(Modifier.height(10.dp))
                                    Text("전표보다 ${won(diff)} 모자라요 — 무엇으로 넣을까요?",
                                        fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFDE68A))
                                    Spacer(Modifier.height(8.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf("예약콜", "호출료", "미션보상", "통행료").forEach { kind ->
                                            OutlinedButton(
                                                onClick = { classify(r, kind, diff) { refreshPlan() } },
                                                enabled = !busy,
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                modifier = Modifier.weight(1f)
                                            ) { Text(kind, fontSize = 11.sp, maxLines = 1) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Button(onClick = { apply() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        val n = p.plan.count { !it.skip }
                        val kept = p.plan.size - n
                        Text(if (kept > 0) "이대로 ${n}건 기록하기  (${kept}건은 그대로 둡니다)"
                             else "이대로 ${n}건 기록하기")
                    }
                }

                if (p != null && p.ok && p.orphans.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    Text("어느 운행에도 못 붙인 전표 줄", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    /* [2026-11-28] 놓친 운행만 여기 오는 게 아니다. 우버 **퀘스트 보상**도 여기 온다.
                     *  실측 11/28: 13:38 에 두 줄이 찍혔다 — 9,300원(운행)과 10,000원(15회 달성 보상).
                     *  보상도 콜ID를 달고 전표에 들어오므로, 운행으로 만들면 가짜 운행이 된다.
                     *  그래서 "운행일 수 있다"고만 말하지 않고 보너스 가능성도 같이 알린다. */
                    Text("앱이 놓친 운행이거나, 우버 퀘스트·프로모션 보상일 수 있어요.", fontSize = 12.sp, color = Color.Gray)
                    Spacer(Modifier.height(4.dp))
                    p.orphans.forEach { Text("· $it", fontSize = 13.sp) }
                }

                if (p != null && p.ok && p.unmatched.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    Text("전표에 없는 운행", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("현금으로 받았거나, 전표 집계시간 밖이에요. 그대로 둡니다.", fontSize = 12.sp, color = Color.Gray)
                    Spacer(Modifier.height(4.dp))
                    p.unmatched.forEach { Text("· $it", fontSize = 13.sp) }
                }

                Spacer(Modifier.height(32.dp))
            }
        }
    }
}

private fun won(v: Int): String = String.format("%,d원", v)

/** 플래그를 기사 말로 옮긴다. 모호한 건 숨기지 않고 알려준다 — 틀린 숫자보다 아는 게 낫다. */
private fun flagNote(flags: List<String>): String? = when {
    flags.contains("split_unknown") ->
        "전표에 같은 시각 두 줄이 있어요. 어느 쪽이 미터요금이고 어느 쪽이 포인트인지 몰라서 합쳐 넣습니다."
    flags.contains("toll_inferred") && flags.contains("promo_split") ->
        "미터요금과 포인트로 나누고, 차액은 통행료로 뺐어요."
    flags.contains("toll_inferred") ->
        "앱이 잡은 금액이 전표 미터요금보다 커요. 차액을 통행료로 뺐습니다."
    flags.contains("promo_split") -> "미터요금과 포인트를 나눠 넣었어요."
    flags.contains("late_row") -> "운행이 끝나고 몇 분 뒤에 찍힌 줄을 이 운행에 붙였어요."
    else -> null
}
