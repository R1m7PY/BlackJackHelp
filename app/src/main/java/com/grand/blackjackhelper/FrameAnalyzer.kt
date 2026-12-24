package com.grand.blackjackhelper

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v5.2 Разбор кадра.
 * Строки собираются из элементов OCR (line-боксы ML Kit бывают пустыми),
 * счёт Hi-Lo считается только по картам в зонах слотов и дилера,
 * дубли и мусор из интерфейса отфильтровываются.
 */
object FrameAnalyzer {

    @Volatile var frames = 0
    @Volatile var ocrOk = 0
    @Volatile var ocrEmpty = 0
    @Volatile var errors = 0
    @Volatile var polls = 0
    @Volatile var pollEmpty = 0
    @Volatile var lastError = ""
    @Volatile var noCapture = false
    @Volatile var svcStart = ""
    @Volatile var intentState = ""
    @Volatile var stage = ""
    @Volatile var debug = ""

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    data class TableState(
        val myScore: Int?,
        val soft: Boolean,
        val canDouble: Boolean,
        val dealerUp: Int?,
        val myTurn: Boolean,
        val waiting: Boolean,
        val myCardsLine: String,
        val myCardsSum: Int?,
        val detail: String
    )

    private data class Tok(val t: String, val cx: Int, val cy: Int, val box: Rect)
    private data class Row(val text: String, val n: String, val cx: Int, val top: Int, val bottom: Int)
    private data class Slot(
        val score: Int?, val cx: Int, val rowTop: Int, val rowBottom: Int,
        val name: String?, val nameBottom: Int
    )

    private val RANK_VALUES = mapOf(
        "2" to 2, "3" to 3, "4" to 4, "5" to 5, "6" to 6, "7" to 7, "8" to 8, "9" to 9,
        "10" to 10, "J" to 10, "Q" to 10, "K" to 10, "A" to 11
    )

    private val zonesRec = HashMap<String, HashMap<Int, Int>>()
    private val zoneScore = HashMap<String, Int?>()
    private val zoneEmpty = HashMap<String, Int>()
    private val zoneMis = HashMap<String, Int>()
    private var roundNum = 0

    fun cardSum(cards: List<Int>): Pair<Int, Boolean> {
        var total = 0; var aces = 0
        for (r in cards) { total += r; if (r == 11) aces++ }
        while (total > 21 && aces > 0) { total -= 10; aces-- }
        return total to (aces > 0)
    }

    private fun norm(s: String): String =
        s.lowercase().replace(Regex("\\s+"), " ").trim()

    fun statusLine(): String {
        val b = StringBuilder()
        b.append("кадр: ").append(frames)
            .append(" · ok: ").append(ocrOk)
            .append(" · пусто: ").append(ocrEmpty).append(" · ошиб.: ").append(errors)
        if (noCapture) b.append(" · НЕТ ЗАХВАТА")
        b.append("\nопрос: ").append(polls)
            .append(" (пустых: ").append(pollEmpty).append(")")
        if (stage.isNotEmpty()) b.append(" · ").append(stage)
        if (svcStart.isNotEmpty()) {
            b.append("\nsvc: ").append(svcStart)
            if (intentState.isNotEmpty()) b.append(" · ").append(intentState)
        }
        if (lastError.isNotEmpty()) b.append("\n").append(lastError.take(80))
        return b.toString()
    }

    fun resetZones() {
        zonesRec.clear()
        zoneScore.clear()
        zoneEmpty.clear()
        zoneMis.clear()
        roundNum++
    }

    private fun feedZone(id: String, cards: List<Int>, score: Int?) {
        val rec = zonesRec.getOrPut(id) { HashMap() }
        val prevScore = zoneScore[id]
        var cleared = false
        if (score != null && prevScore != null && score < prevScore) {
            rec.clear(); roundNum++; cleared = true
        }
        val cur = HashMap<Int, Int>()
        for (r in cards) cur.merge(r, 1, Int::plus)
        if (cards.isEmpty()) {
            val e = (zoneEmpty[id] ?: 0) + 1
            zoneEmpty[id] = e
            if (e >= 3) { rec.clear(); roundNum++ }
            zoneScore[id] = score
            return
        }
        zoneEmpty[id] = 0
        if (!cleared && score != null) {
            val sum = cardSum(cards).first
            if (sum != score) {
                val m = (zoneMis[id] ?: 0) + 1
                zoneMis[id] = m
                if (m >= 2) { rec.clear(); roundNum++; zoneMis[id] = 0 }
            } else zoneMis[id] = 0
        }
        for ((r, c) in cur) {
            val prev = rec[r] ?: 0
            if (c > prev) {
                for (k in prev until c) {
                    StrategyEngine.countCard(r, "z$id:rd$roundNum:$r:$k")
                }
                rec[r] = c
            }
        }
        zoneScore[id] = score
    }

    suspend fun analyze(src: Bitmap, overlayRect: Rect?): TableState {
        frames++
        val text = try {
            withTimeoutOrNull(4000) {
                recognizer.process(InputImage.fromBitmap(src, 0)).await()
            }
        } catch (e: Exception) {
            errors++
            lastError = "OCR: " + (e.message ?: e.javaClass.simpleName)
            null
        }
        if (text == null) {
            if (lastError.isBlank()) lastError = "OCR: таймаут/пусто"
            ocrEmpty++
            return TableState(null, false, false, null, false, false, "", null, "OCR не ответил")
        }
        ocrOk++
        lastError = ""

        val toks = ArrayList<Tok>()
        for (b in text.textBlocks) {
            for (l in b.lines) {
                for (e in l.elements) {
                    val bb = e.boundingBox ?: continue
                    toks.add(Tok(e.text.trim(), bb.centerX(), bb.centerY(), bb))
                }
            }
        }

        val ovr = overlayRect
        if (ovr != null) toks.removeAll { ovr.contains(it.cx, it.cy) }
        if (toks.isEmpty()) {
            debug = "пусто после оверлея"
            return TableState(null, false, false, null, false, false, "", null, "OCR: пусто после оверлея")
        }

        val h = src.height
        val w = src.width

        // — строки из элементов —
        val sorted = toks.sortedBy { it.cy }
        val band = (h * 0.035f).toInt().coerceAtLeast(24)
        val rows = ArrayList<Row>()
        var i = 0
        while (i < sorted.size) {
            val top = sorted[i].box.top
            var bottom = sorted[i].box.bottom
            val group = ArrayList<Tok>()
            group.add(sorted[i])
            var j = i + 1
            while (j < sorted.size && sorted[j].cy <= bottom + band) {
                group.add(sorted[j])
                if (sorted[j].box.bottom > bottom) bottom = sorted[j].box.bottom
                j++
            }
            val g = group.sortedBy { it.cx }
            val joined = g.joinToString(" ") { it.t }
            rows.add(Row(joined, norm(joined), g.map { it.cx }.average().toInt(), top, bottom))
            i = j
        }
        debug = rows.take(4).joinToString(" | ") { it.n.take(22) }

        // — ожидание ставок —
        val waiting = rows.any { r ->
            r.n.contains("ожидан") || r.n.contains("ставок") ||
                    (r.n.contains("начала") && r.n.contains("игр"))
        }
        if (waiting) {
            StrategyEngine.newRound()
            resetZones()
        }

        val turnRow = rows.firstOrNull { it.n.contains("конца") && it.n.contains("хода") }

        // — дилер —
        val dealerScoreRow = rows.firstOrNull { it.n.contains("дил") && it.n.contains("очк") }
        val dealerNameRow = rows.firstOrNull {
            it.n == "дилер" || (it.n.contains("дилер") && it.n.length <= 8)
        }
        var dealerScore: Int? = null
        if (dealerScoreRow != null) {
            val nums = Regex("\\d{1,2}").findAll(dealerScoreRow.n).toList()
            val v = nums.lastOrNull()?.value?.toIntOrNull()
            if (v != null && v in 2..21) dealerScore = v
        }
        if (dealerScore == null && dealerNameRow != null) {
            val near = toks.filter { t ->
                Regex("\\d{1,2}").matches(t.t) &&
                        t.cy < dealerNameRow.top && t.cy > dealerNameRow.top - 250 &&
                        Math.abs(t.cx - dealerNameRow.cx) < w / 4
            }.maxByOrNull { it.cy }
            val v = near?.t?.toIntOrNull()
            if (v != null && v in 2..21) dealerScore = v
        }
        val dealerZoneTop = maxOf(
            dealerNameRow?.bottom ?: 0,
            dealerScoreRow?.bottom ?: 0
        ) + 5
        val dealerCx = dealerNameRow?.cx ?: dealerScoreRow?.cx ?: -1
        var dealerZoneBottom = (h * 0.75f).toInt()
        if (turnRow != null && turnRow.top > dealerZoneTop) {
            dealerZoneBottom = minOf(dealerZoneBottom, turnRow.top - 5)
        }
        if (dealerCx > 0 && dealerZoneTop > 0 && dealerZoneBottom > dealerZoneTop) {
            val cards = cardsInZone(toks, dealerZoneTop, dealerZoneBottom, dealerCx, w / 5, w)
            feedZone("d", cards, dealerScore)
        }

        // — слоты игроков —
        val slots = ArrayList<Slot>()
        for (r in rows) {
            if (!r.n.contains("очки") || r.n.contains("дил")) continue
            val nums = Regex("\\d{1,2}").findAll(r.n).toList()
            var score: Int? = nums.lastOrNull()?.value?.toIntOrNull()
            if (score != null && score > 21) score = null
            if (score == null) {
                val near = toks.filter { t ->
                    Regex("\\d{1,2}").matches(t.t) &&
                            t.cy > r.bottom && t.cy < r.bottom + 200 &&
                            Math.abs(t.cx - r.cx) < w / 4
                }.minByOrNull { it.cy }
                val v = near?.t?.toIntOrNull()
                if (v != null && v <= 21) score = v
            }
            val nameTok = toks.filter { t ->
                t.box.bottom < r.top && t.box.bottom > r.top - (h * 0.45f).toInt() &&
                        Math.abs(t.cx - r.cx) < w / 3 &&
                        t.t.length in 2..20 && !RANK_VALUES.containsKey(t.t) &&
                        !t.t.contains("очки", true) && !t.t.contains("дил", true)
            }.maxByOrNull { it.cy }
            slots.add(Slot(score, r.cx, r.top, r.bottom, nameTok?.t, nameTok?.box?.bottom ?: 0))
        }

        // — зоны слотов: считаем карты —
        for (s in slots) {
            if (s.name?.lowercase()?.contains("свободно") == true) continue
            if (s.score == null || s.score <= 0) continue
            val zoneTop = s.nameBottom + 10
            val zoneBottom = s.rowTop - 5
            if (zoneBottom - zoneTop < (h * 0.05f)) continue
            val cards = cardsInZone(toks, zoneTop, zoneBottom, s.cx, w / 7, w)
            feedZone("s${s.cx / 100}", cards, s.score)
        }

        // — чей ход —
        val isDealerTurn = turnRow != null &&
                (turnRow.n.contains("дилера") || turnRow.n.contains("диллера"))
        val turnName = if (turnRow == null) "" else
            turnRow.n.substringAfter("хода", "")
                .replace(Regex("\\d{1,2}:\\d{2}"), "").trim()

        val myTurn = when {
            turnRow == null || isDealerTurn -> false
            turnName.isNotEmpty() && slots.count { it.score != null && it.score > 0 } >= 2 ->
                slots.any { it.name != null && it.name.lowercase().contains(turnName) }
            else -> true
        }

        val occupied = slots.filter { it.score != null && it.score > 0 }
        val mine = when {
            myTurn && turnName.isNotEmpty() ->
                slots.firstOrNull { it.name != null && it.name.lowercase().contains(turnName) }
                    ?: occupied.firstOrNull()
            occupied.size == 1 -> occupied[0]
            else -> null
        }

        // — мои карты —
        var soft = false
        var canDouble = true
        var myCardsLine = ""
        var myCardsSum: Int? = null
        if (mine != null) {
            val zoneTop = mine.nameBottom + 10
            val zoneBottom = mine.rowTop - 5
            if (zoneBottom > zoneTop) {
                val cards = cardsInZone(toks, zoneTop, zoneBottom, mine.cx, w / 7, w)
                if (cards.isNotEmpty()) {
                    myCardsLine = cards.joinToString(" ") { if (it == 11) "A" else it.toString() }
                    val (sum, s2) = cardSum(cards)
                    myCardsSum = sum
                    soft = s2
                    canDouble = cards.size == 2
                }
            }
        }

        val dealerUp: Int? = if (myTurn) {
            when (dealerScore) {
                null -> null
                else -> if (dealerScore in 2..11) dealerScore else null
            }
        } else null

        val myScore = mine?.score

        val detail = when {
            waiting -> "Ожидание ставок… · счёт: ${StrategyEngine.runningCount}"
            !myTurn -> "Ход дилера/других · счёт: ${StrategyEngine.runningCount}"
            myScore == null || dealerUp == null ->
                "нет данных (счёт ${StrategyEngine.runningCount})"
            else -> {
                val bet = StrategyEngine.betSuggestion()
                "ты: $myScore · дилер: $dealerUp · счёт: ${StrategyEngine.runningCount}" +
                        (bet?.let { " · ставка: $it" } ?: "")
            }
        }

        return TableState(myScore, soft, canDouble, dealerUp, myTurn, waiting, myCardsLine, myCardsSum, detail)
    }

    private fun cardsInZone(
        toks: List<Tok>, zoneTop: Int, zoneBottom: Int, centerX: Int, xHalf: Int, w: Int
    ): List<Int> {
        val raw = toks.filter { t ->
            RANK_VALUES.containsKey(t.t) && t.cy in zoneTop..zoneBottom &&
                    Math.abs(t.cx - centerX) < xHalf
        }.sortedBy { it.cx }
        val out = ArrayList<Int>()
        val gap = (w * 0.02f).toInt().coerceAtLeast(24)
        var lastCx = -100000
        for (t in raw) {
            if (out.isNotEmpty() && t.cx - lastCx < gap) continue // второй угол той же карты
            out.add(RANK_VALUES[t.t]!!)
            lastCx = t.cx
        }
        return out
    }
}
