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
    val before: Int, val after: Int, val toll: Int, val flags: List<String>, val rows: String
)

private data class Parsed(
    val ok: Boolean,
    val businessDate: String,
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

    /** 사진 → 1600px/JPEG82 → base64. 비전 모델 권장 해상도. 더 키워도 정확도는 안 오르고 비용만 는다. */
    fun toB64(uri: Uri): String? = try {
        val bmp = ctx.contentResolver.openInputStream(uri).use { android.graphics.BitmapFactory.decodeStream(it) }
        if (bmp == null) null else {
            val lng = maxOf(bmp.width, bmp.height)
            val send = if (lng > 1600) {
                val s = 1600f / lng
                android.graphics.Bitmap.createScaledBitmap(bmp,
                    (bmp.width * s).toInt().coerceAtLeast(1), (bmp.height * s).toInt().coerceAtLeast(1), true)
            } else bmp
            val bos = java.io.ByteArrayOutputStream()
            send.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bos)
            android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
        }
    } catch (e: Exception) { null }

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
    } catch (e: Exception) { null }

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
                    b?.optInt("fare") ?: 0, af?.optInt("fare") ?: 0, af?.optInt("toll") ?: 0, fl, rowTxt.toString()))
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
                unm.add("${x.optString("time")}  ${x.optString("platform")}  ${won(x.optInt("fare"))}")
            }
        }
        return Parsed(o.optBoolean("ok", false), o.optString("business_date", ""),
            o.optJSONObject("doc")?.toString() ?: "", probs, plan, orph, unm)
    }

    fun upload(uri: Uri) {
        busy = true; parsed = null; done = null; status = "전표를 읽는 중… (20초쯤 걸려요)"
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                val b64 = toB64(uri) ?: return@withContext null
                post(JSONObject().apply {
                    put("user_id", userId); put("image_b64", b64); put("media_type", "image/jpeg")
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
                done?.let {
                    Spacer(Modifier.height(16.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9))) {
                        Text("✅  $it", Modifier.padding(14.dp), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }

                val p = parsed
                if (p != null && !p.ok) {
                    Spacer(Modifier.height(12.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE))) {
                        Column(Modifier.padding(14.dp)) {
                            Text("검산에 걸렸어요", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Spacer(Modifier.height(6.dp))
                            p.problems.forEach { Text("· $it", fontSize = 13.sp) }
                            Spacer(Modifier.height(8.dp))
                            Text("대부분 전표 위아래가 잘려서예요. 총합계부터 마지막 줄까지 한 화면에 들어오게 찍어주세요.",
                                fontSize = 12.sp, color = Color.Gray)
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
                                Text("${won(r.before)}  →  ${won(r.after)}" + if (r.toll > 0) "   (통행료 ${won(r.toll)} 별도)" else "",
                                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                Text("전표: ${r.rows}", fontSize = 12.sp, color = Color.Gray)
                                flagNote(r.flags)?.let {
                                    Spacer(Modifier.height(4.dp))
                                    Text("⚠ $it", fontSize = 12.sp, color = Color(0xFFB26A00))
                                }
                            }
                        }
                    }
                    Button(onClick = { apply() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("이대로 ${p.plan.size}건 기록하기")
                    }
                }

                if (p != null && p.ok && p.orphans.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    Text("어느 운행에도 못 붙인 전표 줄", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("앱이 기록을 통째로 놓친 운행일 수 있어요. 직접 추가해주세요.", fontSize = 12.sp, color = Color.Gray)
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
