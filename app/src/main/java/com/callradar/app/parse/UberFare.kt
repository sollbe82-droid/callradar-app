package com.callradar.app.parse

/* ════════════════════════════════════════════════════════════════
 * [2026-12-13] 우버 요금 화면 읽기 — **순수 함수**로 떼어냈다.
 *
 *  왜: 이 계산이 NaviIntentReceiver(3,300줄) 안에 상태 변수와 섞여 있어서
 *   ① 고칠 때마다 다른 곳이 깨졌고(11/26 최종금액 → 12/02 안내문 → 12/12 통행료),
 *   ② 실제 화면으로 시험해 볼 방법이 없었다. 폰에서 운행을 해봐야 알았다.
 *  이제 "화면 글자 → 금액" 만 여기서 하고, 저장·로그·트립 상태는 서비스가 한다.
 *  src/test 의 UberFareTest 가 기사들이 실제로 본 화면으로 매 빌드 검사한다.
 *
 *  규칙(대표 확인):
 *   · 미터 요금 = 기사가 친 금액.  최종 금액 = 미터 + 통행료 + 호출료(우버가 더해서 보여준다).
 *   · 차액 가르기: '통행' 라벨 금액 > 호출료 고정액(3천·5천·1만) > 그 밖은 통행료.
 *   · 미터는 3,000 미만일 수 없다(기본요금 3,800~4,800) — 그 아래는 치는 중간값.
 * ════════════════════════════════════════════════════════════════ */
object UberFare {

    val TOLL_LABELS = Regex("(?:통행\\s*요금|통행료|유료\\s*도로(?:\\s*이용료)?|하이패스)(?:\\s*및\\s*기타\\s*부과\\s*비용)?[\\s:·]{0,6}\\+?\\s*₩?\\s*([0-9,]{1,9})")
    val TOLL_NONE = Regex("통행료가?\\s*(?:발생하지\\s*않|없|미발생)")
    val CALL_FEES = setOf(3000, 5000, 10000)

    fun floor(v: Int): Int = if (v in 1..2999) 0 else v

    /** '통행' 라벨이 붙은 금액. 없으면 0. */
    fun extractToll(allText: String): Int {
        if (TOLL_NONE.containsMatchIn(allText)) return 0
        val m = TOLL_LABELS.find(allText) ?: return 0
        val v = m.groupValues[1].replace(",", "").toIntOrNull() ?: 0
        return if (v in 100..100000) v else 0
    }

    /** "입력하신 요금이 맞습니까?" 확인창의 [미터, 통행, 추가]. 합이 안 맞으면 null. */
    fun confirmBreakdown(allText: String): Triple<Int, Int, Int>? {
        val i = allText.indexOf("입력하신 요금이 맞습니까"); if (i < 0) return null
        val nums = Regex("([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)\\s*원").findAll(allText.substring(i))
            .mapNotNull { it.groupValues[1].replace(",", "").toIntOrNull() }.take(4).toList()
        if (nums.size >= 4 && nums[0] > 0 && nums[1] + nums[2] + nums[3] == nums[0]) return Triple(nums[1], nums[2], nums[3])
        if (nums.size >= 3 && nums[0] > 0 && nums[1] + nums[2] == nums[0]) return Triple(nums[1], nums[2], 0)
        return null
    }

    data class MeterRead(val meter: Int, val final: Int, val labelToll: Int, val autoPay: Boolean, val tollWordButNoAmount: Boolean)
    data class Split(val toll: Int, val promo: Int, val how: String)

    private fun num(x: String): Int? =
        Regex("^[+]?₩?\\s*([0-9][0-9,]*)$").find(x.trim())?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()

    /** 미터 입력창('미터 요금만 입력' / '확인하고 계속하기') 한 프레임을 읽는다. 해당 화면이 아니면 null. */
    fun readMeterScreen(lines: List<String>): MeterRead? {
        val allText = lines.joinToString("\n")
        if (allText.contains("수금") || allText.contains("콜 완료")) return null
        if (!(allText.contains("미터 요금만 입력") || allText.contains("확인하고 계속하기"))) return null

        // 최종 금액 라벨 — 안내문("1개 항목이 최종 금액에 자동으로 추가됩니다")은 빼고 마지막 라벨(12/02)
        val finalLabelIdx = lines.indexOfLast { (it.contains("최종 금액") || it.contains("최종금액")) && !it.contains("추가") }
        var final = 0
        if (finalLabelIdx >= 0) {
            // 같은 줄에 붙어 오거나(“최종 금액 ₩3,830”) 다음 1~2줄에 온다
            final = Regex("([0-9][0-9,]{3,})").find(lines[finalLabelIdx].substringAfter("금액"))?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: 0
            if (final == 0) for (j in finalLabelIdx + 1 until minOf(lines.size, finalLabelIdx + 3)) { val v = num(lines[j]); if (v != null) { final = v; break } }
        }
        val tollLabelIdx = lines.indexOfFirst { it.contains("통행료") || it.contains("통행 요금") || it.contains("하이패스") }
        val labelIdx = lines.indexOfFirst { it.contains("미터 요금만 입력") }
        var meter = 0
        if (labelIdx >= 0) {
            for (j in (labelIdx + 1) until lines.size) {
                if (finalLabelIdx >= 0 && (j == finalLabelIdx || j == finalLabelIdx + 1)) continue     // 11/26: 최종 금액은 미터가 아니다
                if (tollLabelIdx >= 0 && (j == tollLabelIdx || j == tollLabelIdx + 1)) continue       // 12/02: 통행료 줄
                val v = Regex("([0-9,]{2,})").find(lines[j].replace("₩", "").trim())?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull() ?: 0
                if (v in 3000..500000 && v > meter) meter = v
            }
        }
        val labelToll = extractToll(allText)
        return MeterRead(
            meter = meter, final = final, labelToll = labelToll,
            autoPay = allText.replace(" ", "").contains("자동결제"),
            tollWordButNoAmount = labelToll == 0 && allText.contains("통행") && !TOLL_NONE.containsMatchIn(allText),
        )
    }

    /** 최종 − 미터 차액을 통행료/호출료로 가른다. 가를 게 없으면 null. */
    fun split(meter: Int, final: Int, labelToll: Int): Split? {
        if (meter < 3000 || final <= meter) return if (labelToll > 0) Split(labelToll, 0, "라벨통행료=$labelToll") else null
        val gap = final - meter
        if (gap > 150000) return if (labelToll > 0) Split(labelToll, 0, "라벨통행료=$labelToll") else null
        return when {
            labelToll > 0 -> Split(labelToll, maxOf(0, gap - labelToll), "라벨통행료=$labelToll+호출료=${maxOf(0, gap - labelToll)}")
            gap in CALL_FEES -> Split(0, gap, "호출료=$gap")
            gap >= 100 -> Split(gap, 0, "통행료=$gap")
            else -> null
        }
    }

    /** 타이핑 중 화면(노드 텍스트 목록)에서 [통행료, 호출료].
     *  같은 프레임의 미터칸 숫자와 최종 금액은 항상 '최종 = 미터 + 통행료(+호출료)' 이다 — 치는 중간(630)이어도.
     *  그래서 미터가 0·중간값이어도 차액은 정확하다(12/08 실측: 미터 0 → 최종 3,200, 미터 630 → 최종 3,830).
     *  12/12 #95464: 키패드가 통행료 줄을 가려 라벨을 못 찾던 것을 이걸로 잡는다. */
    fun typedExtras(lines: List<String>): Pair<Int, Int> {
        val st = lines.joinToString("\n")
        if (TOLL_NONE.containsMatchIn(st)) return 0 to 0
        val labelToll = extractToll(st)
        val mi = lines.indexOfFirst { it.contains("미터 요금만 입력") || it.contains("미터요금만입력") }
        var meter = -1
        if (mi >= 0) for (j in mi + 1 until minOf(lines.size, mi + 4)) { val v = num(lines[j]); if (v != null) { meter = v; break } }
        val fi = lines.indexOfLast { (it.contains("최종 금액") || it.contains("최종금액")) && !it.contains("추가") }
        var fin = -1
        if (fi >= 0) for (j in fi + 1 until minOf(lines.size, fi + 3)) { val v = num(lines[j]); if (v != null) { fin = v; break } }
        if (meter < 0 || fin <= meter) return labelToll to 0
        val gap = fin - meter
        if (gap > 150000) return labelToll to 0
        return when {
            labelToll > 0 -> labelToll to maxOf(0, gap - labelToll)
            gap in CALL_FEES -> 0 to gap
            gap >= 100 -> gap to 0
            else -> 0 to 0
        }
    }
}
