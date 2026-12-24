package com.grand.blackjackhelper

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v5.3 Разбор кадра.
 * Ключевые отличия от v5.2:
 * - OCR читает кириллицу «похожими» латинскими буквами (Свободно → cbo60ah0,
 *   До конца хода → do kohla do kohua), поэтому совпадение фраз идёт по классам
 *   символов (o/0=о, h=н, k=к/х, m=и, l=ц/л, d/u/n=д …).
 * - Строки и «Очки» ищутся по токенам OCR, а не только по русским подстрокам.
 * - Карты считаются только по верхним углам (нижние углы карт часто
 *   перевёрнуты: 9 читается как 6).
 * - Полный список элементов OCR копится в dumpLog (кнопка «Лог в Загрузки»).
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
    @Volatile var capW = 0
    @Volatile var capH = 0
    @Volatile var debug = ""

    val dumpLog = ArrayList<String>()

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
    private data class Marker(
        val tok: Tok, val score: Int?, val isDealer: Boolean, val numBottom: Int,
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

    // ——— классы символов: что OCR выдаёт вместо кириллицы ———
    private val CLS: Map<Char, String> = buildMap {
        for (c in 'а'..'я') if (c != 'ё') put(c, "" + c)
        put('ё', "е")
        put('a', "а"); put('e', "е"); put('o', "о"); put('0', "о")
        put('c', "сц"); put('y', "у"); put('x', "х"); put('k', "кх")
        put('h', "н"); put('p', "р"); put('t', "т"); put('m', "им")
        put('i', "и"); put('j', "и"); put('u', "ди"); put('d', "д")
        put('n', "д"); put('g', "д"); put('l', "цл"); put('b', "вь")
        put('v', "в"); put('3', "з"); put('6', "б"); put('4', "ч")
        put('s', "с"); put('w', "ш"); put('r', "р"); put('f', "ф")
        put('z', "з"); put('q', "к")
    }

    // вхождение фразы как подпоследовательности с учётом классов
    private fun hasSub(text: String, phrase: String): Boolean {
        var i = 0
        for (c in text) {
            if (i == phrase.length) return true
            val set = CLS[c.lowercaseChar()] ?: continue
            if (set.contains(phrase[i])) i++
        }
        return i == phrase.length
    }

    private fun lastNum(s: String): Int? {
        val cleaned = s.replace(Regex("\\d{1,2}\\s*:\\s*\\d{2}"), " ")
        return Regex("\\d{1,2}").findAll(cleaned).lastOrNull()?.value?.toIntOrNull()
    }

    fun statusLine(): String {
        val b = StringBuilder()
        b.append("кадр: ").append(frames)
            .append(" · ok: ").append(ocrOk)
            .append(" · пусто: ").append(ocrEmpty).append(" · ошиб.: ").append(errors)
        if (noCapture) b.append(" · НЕТ ЗАХВАТА")
        b.append("\nопрос: ").append(polls)
            .append(" (пустых: ").append(pollEmpty).append(")")
        if (stage.isNotEmpty()) b.append(" · ").append(stage)
        if (capW > 0) b.append(" · буфер ").append(capW).append("×").append(capH)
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
        var nBlocks = 0
        for (b in text.textBlocks) {
            nBlocks++
            for (l in b.lines) {
                for (e in l.elements) {
                    val bb = e.boundingBox ?: continue
                    val t = e.text.trim()
                    if (t.isEmpty()) continue
                    toks.add(Tok(t, bb.centerX(), bb.centerY(), bb))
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

        // — выгрузка для отладки (кнопка «Лог в Загрузки» в приложении) —
        synchronized(dumpLog) {
            dumpLog.add(
                "=== кадр $frames · буфер ${w}x$h · блоков $nBlocks · элементов ${toks.size} ===\n" +
                        rows.joinToString("\n") {
                            "строка y${it.top}..${it.bottom} x${it.cx}: ${it.text}"
                        } +
                        "\nэлементы:\n" + toks.joinToString("\n") {
                            "«${it.t}» @${it.cx},${it.cy} [${it.box.left},${it.box.top},${it.box.right},${it.box.bottom}]"
                        }
            )
            while (dumpLog.size > 30) dumpLog.removeAt(0)
        }
        debug = rows.take(8).joinToString(" | ") { it.n.take(12) }

        // — маркеры очков: токены, похожие на «Очки» —
        val markers = ArrayList<Marker>()
        for (t in toks) {
            if (!hasSub(t.t, "очи")) continue
            val isDealer = hasSub(t.t, "дил") || toks.any { o ->
                o !== t && Math.abs(o.cy - t.cy) < band && o.cx >= t.cx &&
                        Math.abs(o.cx - t.cx) < w / 4 && hasSub(o.t, "дил")
            }
            var score: Int? = null
            var numBottom = t.box.bottom
            val v = lastNum(t.t)
            if (v != null && v in 0..21) { score = v }
            if (score == null) {
                val near = toks.filter { o ->
                    o !== t && Regex("\\d{1,2}").matches(o.t) &&
                            o.cy >= t.cy && o.cy < t.cy + (h * 0.08f).toInt() &&
                            Math.abs(o.cx - t.cx) < w * 0.08f
                }.minByOrNull { it.cy }
                if (near != null) {
                    val v2 = near.t.toIntOrNull()
                    if (v2 != null && v2 <= 21) { score = v2; numBottom = near.box.bottom }
                }
            }
            val nameTok = toks.filter { o ->
                o !== t && o.box.bottom < t.box.top &&
                        o.box.bottom > t.box.top - (h * 0.45f).toInt() &&
                        Math.abs(o.cx - t.cx) < w / 3 &&
                        o.t.length in 2..20 && !RANK_VALUES.containsKey(o.t) &&
                        !hasSub(o.t, "очи") && !hasSub(o.t, "дил") && !hasSub(o.t, "сво6")
            }.maxByOrNull { it.cy }
            val nm = nameTok?.t?.filter { it.isLetterOrDigit() || it == '_' }
            markers.add(Marker(t, score, isDealer, numBottom, nm, nameTok?.box?.bottom ?: 0))
        }
        val uniq = ArrayList<Marker>()
        for (m in markers.sortedWith(compareBy({ it.tok.cy }, { it.tok.cx }))) {
            if (uniq.any { u ->
                    Math.abs(u.tok.cx - m.tok.cx) < w * 0.08f &&
                            Math.abs(u.tok.cy - m.tok.cy) < band * 2
                }) continue
            uniq.add(m)
        }

        val dealerM = uniq.firstOrNull { it.isDealer }
        val occupied = uniq.filter { !it.isDealer && it.score != null && it.score > 0 }

        // — строка хода: «До конца хода <ник>» в любом начертании —
        val turnRow = rows.firstOrNull {
            it.n.contains("конца") || it.n.contains("хода") ||
                    hasSub(it.text, "кона") || hasSub(it.text, "хода")
        }
        val isDealerTurn = turnRow != null &&
                (turnRow.n.contains("дил") || hasSub(turnRow.text, "дил"))

        val noRanksOnTable = toks.none {
            RANK_VALUES.containsKey(it.t) && it.cy > h * 0.2f && it.cy < h * 0.85f
        }
        val waiting = rows.any { r ->
            r.n.contains("ожидан") || r.n.contains("ставок") ||
                    (r.n.contains("начала") && r.n.contains("игр"))
        } ||
                rows.any { hasSub(it.text, "ставок") } ||
                rows.any { hasSub(it.text, "начал") } ||
                (turnRow == null && occupied.isEmpty() && dealerM?.score == null && noRanksOnTable)

        if (waiting) {
            StrategyEngine.newRound()
            resetZones()
        }

        val myTurn = when {
            turnRow == null || isDealerTurn || occupied.isEmpty() -> false
            occupied.size == 1 -> true
            else -> occupied.any {
                it.name != null && it.name.length >= 2 &&
                        turnRow.text.contains(it.name, ignoreCase = true)
            }
        }

        val mine = when {
            myTurn && turnRow != null ->
                occupied.firstOrNull {
                    it.name != null && it.name.length >= 2 &&
                            turnRow.text.contains(it.name, ignoreCase = true)
                } ?: occupied.firstOrNull()
            occupied.size == 1 -> occupied[0]
            else -> null
        }

        // — зона дилера —
        var dealerUp: Int? = null
        if (!waiting && dealerM != null) {
            val dScore = dealerM.score
            val zoneTop = dealerM.numBottom + 5
            var zoneBottom = (h * 0.75f).toInt()
            if (turnRow != null && turnRow.top > zoneTop) {
                zoneBottom = minOf(zoneBottom, turnRow.top - 5)
            }
            if (zoneBottom > zoneTop) {
                val zoneH = zoneBottom - zoneTop
                val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
                val cards = cardsInZone(toks, zoneTop, zoneTop + cut, dealerM.tok.cx, w / 5, w)
                feedZone("d", cards, dScore)
                if (myTurn) dealerUp = dScore?.takeIf { it in 2..11 }
            }
        }

        // — зоны слотов —
        for (m in uniq) {
            if (waiting || m.isDealer) continue
            if (m.score == null || m.score <= 0) continue
            val zoneTop = if (m.nameBottom > 0) m.nameBottom + 10
            else m.tok.box.top - (h * 0.20f).toInt()
            val zoneBottom = m.tok.box.top - 5
            if (zoneBottom - zoneTop < (h * 0.05f)) continue
            val zoneH = zoneBottom - zoneTop
            val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
            val cards = cardsInZone(toks, zoneTop, zoneTop + cut, m.tok.cx, w / 7, w)
            feedZone("s${m.tok.cx / 100}", cards, m.score)
        }

        // — мои карты —
        var soft = false
        var canDouble = true
        var myCardsLine = ""
        var myCardsSum: Int? = null
        if (!waiting && mine != null) {
            val zoneTop = if (mine.nameBottom > 0) mine.nameBottom + 10
            else mine.tok.box.top - (h * 0.20f).toInt()
            val zoneBottom = mine.tok.box.top - 5
            if (zoneBottom > zoneTop) {
                val zoneH = zoneBottom - zoneTop
                val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
                val cards = cardsInZone(toks, zoneTop, zoneTop + cut, mine.tok.cx, w / 7, w)
                if (cards.isNotEmpty()) {
                    myCardsLine = cards.joinToString(" ") { if (it == 11) "A" else it.toString() }
                    val (sum, s2) = cardSum(cards)
                    myCardsSum = sum
                    soft = s2
                    canDouble = cards.size == 2
                }
            }
        }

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
