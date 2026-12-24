package com.grand.blackjackhelper

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v3. Разбор кадра + диагностика.
 * Счётчики frames/ocrOk/ocrEmpty/errors видны в плавающем окне —
 * по ним сразу видно, где рвётся цепочка.
 */
object FrameAnalyzer {

    // — диагностика —
    @Volatile var frames = 0
    @Volatile var ocrOk = 0
    @Volatile var ocrEmpty = 0
    @Volatile var errors = 0
    @Volatile var polls = 0      // попыток взять кадр
    @Volatile var pollEmpty = 0  // из них поверхность отдала null
    @Volatile var lastError = ""
    @Volatile var noCapture = false
    @Volatile var svcStart = ""     // время запуска службы (диагностика перезапусков)
    @Volatile var intentState = ""  // дошёл ли интент запуска
    @Volatile var stage = ""        // последний пройденный этап захвата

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

    private val RANK_VALUES = mapOf(
        "2" to 2, "3" to 3, "4" to 4, "5" to 5, "6" to 6, "7" to 7, "8" to 8, "9" to 9,
        "10" to 10, "J" to 10, "Q" to 10, "K" to 10, "A" to 11
    )

    fun cardSum(cards: List<Int>): Pair<Int, Boolean> {
        var total = 0; var aces = 0
        for (r in cards) { total += r; if (r == 11) aces++ }
        while (total > 21 && aces > 0) { total -= 10; aces-- }
        return total to (aces > 0)
    }

    fun statusLine(): String {
        val b = StringBuilder()
        b.append("кадр: ").append(frames)
            .append(" · ok: ").append(ocrOk)
            .append(" · пусто: ").append(ocrEmpty)
            .append(" · ошиб.: ").append(errors)
        if (noCapture) b.append(" · НЕТ ЗАХВАТА")
        b.append("\nопрос: ").append(polls)
            .append(" (пустых: ").append(pollEmpty).append(")")
        if (stage.isNotEmpty()) b.append(" · ").append(stage)
        if (svcStart.isNotEmpty()) {
            b.append("\nsvc: ").append(svcStart)
            if (intentState.isNotEmpty()) b.append(" · ").append(intentState)
        }
        if (lastError.isNotEmpty()) {
            b.append("\n").append(lastError.take(80))
        }
        return b.toString()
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
        val lines = ArrayList<Tok>()
        for (b in text.textBlocks) {
            for (l in b.lines) {
                val lb = l.boundingBox
                if (lb != null) lines.add(Tok(l.text.trim(), lb.centerX(), lb.centerY(), lb))
                for (e in l.elements) {
                    val bb = e.boundingBox ?: continue
                    toks.add(Tok(e.text.trim(), bb.centerX(), bb.centerY(), bb))
                }
            }
        }

        // исключаем собственное плавающее окно
        val ovr = overlayRect
        if (ovr != null) {
            toks.removeAll { ovr.contains(it.cx, it.cy) }
            lines.removeAll { ovr.contains(it.cx, it.cy) }
        }
        if (toks.isEmpty() && lines.isEmpty())
            return TableState(null, false, false, null, false, false, "", null, "OCR: пусто после оверлея")

        val h = src.height
        val w = src.width

        val waiting = lines.any {
            it.t.contains("Ожидание ставок", true) || it.t.contains("До начала игры", true)
        }
        if (waiting) StrategyEngine.newRound()

        val turnLine = lines.firstOrNull { it.t.contains("До конца хода", true) }
        val myTurn = turnLine != null && !turnLine.t.contains("дилера", true)
        val turnName = turnLine?.t?.substringAfterLast("хода", "")?.trim().orEmpty()

        // очки диллера
        val dealerLabel = lines.firstOrNull { it.t.contains("диллера", true) }
        var dealerScore: Int? = null
        if (dealerLabel != null) {
            val m = Regex("(\\d{1,2})\\s*$").find(dealerLabel.t)
            if (m != null) dealerScore = m.groupValues[1].toInt()
        }
        if (dealerScore == null && dealerLabel != null) {
            val near = toks.filter { tok ->
                tok.t.matches(Regex("\\d{1,2}")) &&
                        tok.cy >= dealerLabel.cy - 60 &&
                        tok.cy <= dealerLabel.cy + 400 &&
                        Math.abs(tok.cx - dealerLabel.cx) < w / 3
            }.minByOrNull { Math.abs(it.cy - dealerLabel.cy) }
            if (near != null) dealerScore = near.t.toIntOrNull()
        }
        val dealerUp: Int? = if (myTurn) {
            when (val ds = dealerScore) {
                1 -> 11
                in 2..11 -> ds
                else -> null
            }
        } else null

        // слоты игроков
        data class Slot(val value: Int, val cx: Int, val labCy: Int, val nameCy: Int, val name: String?)
        val slots = ArrayList<Slot>()
        for (lab in toks.filter { it.t.contains("Очки", true) && !it.t.contains("диллера", true) }) {
            val num = toks.filter { tok ->
                tok.t.matches(Regex("\\d{1,2}")) &&
                        tok.cy >= lab.cy - 30 && tok.cy <= lab.cy + 350 &&
                        Math.abs(tok.cx - lab.cx) < w / 4
            }.minByOrNull { Math.abs(it.cy - lab.cy) } ?: continue
            val nameTok = toks.filter {
                it.cy < lab.cy - 40 && it.cy > lab.cy - 900 &&
                        Math.abs(it.cx - lab.cx) < w / 2 &&
                        it.t.length in 2..20 && !RANK_VALUES.containsKey(it.t) &&
                        !it.t.contains("Очки", true)
            }.maxByOrNull { it.cy }
            slots.add(Slot(num.t.toIntOrNull() ?: 0, lab.cx, lab.cy, nameTok?.cy ?: 0, nameTok?.t))
        }

        val occupied = slots.filter { it.value > 0 }
        val mine = when {
            myTurn && turnName.isNotEmpty() ->
                occupied.firstOrNull { it.name != null && it.name.contains(turnName, true) }
                    ?: occupied.firstOrNull { it.name != null && turnName.contains(it.name, true) }
                    ?: occupied.firstOrNull()
            occupied.size == 1 -> occupied[0]
            else -> null
        }
        val myScore = mine?.value

        // наши карты
        var soft = false
        var canDouble = true
        var myCardsLine = ""
        var myCardsSum: Int? = null
        if (mine != null) {
            val zoneTop = mine.nameCy + 30
            val zoneBottom = mine.labCy - 10
            val myCardToks = toks.filter { tok ->
                RANK_VALUES.containsKey(tok.t) &&
                        tok.cy in zoneTop..zoneBottom &&
                        Math.abs(tok.cx - mine.cx) < w / 7
            }.sortedBy { it.cx }
            for (c in myCardToks) {
                val gx = c.cx / 80; val gy = c.cy / 80
                StrategyEngine.countCard(RANK_VALUES[c.t]!!, "r:${c.t}@$gx,$gy")
            }
            if (myCardToks.isNotEmpty()) {
                myCardsLine = myCardToks.joinToString(" ") { it.t }
                val (sum, s2) = cardSum(myCardToks.map { RANK_VALUES[it.t]!! })
                myCardsSum = sum
                soft = s2
                canDouble = myCardToks.size == 2
            }
        }

        // все карты стола — для счёта Hi-Lo
        val topCut = (h * 0.82f).toInt()
        val allCards = toks.filter { RANK_VALUES.containsKey(it.t) && it.cy < topCut }
        for (c in allCards) {
            val gx = c.cx / 80; val gy = c.cy / 80
            StrategyEngine.countCard(RANK_VALUES[c.t]!!, "r:${c.t}@$gx,$gy")
        }

        val detail = when {
            waiting -> "Ожидание ставок…"
            !myTurn -> "Ход дилера/других · счёт: ${StrategyEngine.runningCount}"
            myScore == null || dealerUp == null ->
                "нет данных (счёт ${StrategyEngine.runningCount}) · вижу: " +
                        toks.take(10).joinToString("|") { it.t }
            else -> {
                val bet = StrategyEngine.betSuggestion()
                "ты: $myScore · дилер: $dealerUp · счёт: ${StrategyEngine.runningCount}" +
                        (bet?.let { " · ставка: $it" } ?: "")
            }
        }

        return TableState(myScore, soft, canDouble, dealerUp, myTurn, waiting, myCardsLine, myCardsSum, detail)
    }
}
