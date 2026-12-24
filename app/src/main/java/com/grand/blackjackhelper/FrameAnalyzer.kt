package com.grand.blackjackhelper

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v5.4 Разбор кадра (переработан по фактическому OCR-логу).
 * - OCR читает кириллицу «похожими» латинскими буквами, причём по-разному
 *   даже для одного слова (Очки → oukm/oykm, Дилера → annepa/aunep/amnep,
 *   конца → kohla/kona/kohua/kohl). Фразы сравниваются по классам символов
 *   и по спискам реальных начертаний.
 * - Счёт Hi-Lo ведётся по ДЕЛЬТЕ очков зоны: «Очки» выросли на N — учтена
 *   карта достоинства N. Углы карт остаются резервным источником.
 * - Захват снимает и само плавающее окно — его текст отфильтровывается
 *   по прямоугольнику окна (координаты берутся с экрана) и по служебным
 *   фразам окна (страховка, если прямоугольник сместился).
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

    // зоны: рек-словарь рангов, дельта-счёт, диагностика
    private val zonesRec = HashMap<String, HashMap<Int, Int>>()
    private val zoneLast = HashMap<String, Int?>()
    private val zoneEmpty = HashMap<String, Int>()
    private val zoneSeenAt = HashMap<String, Int>()
    private var roundNum = 0

    fun cardSum(cards: List<Int>): Pair<Int, Boolean> {
        var total = 0; var aces = 0
        for (r in cards) { total += r; if (r == 11) aces++ }
        while (total > 21 && aces > 0) { total -= 10; aces-- }
        return total to (aces > 0)
    }

    private fun norm(s: String): String =
        s.lowercase().replace(Regex("\\s+"), " ").trim()

    // ——— классы символов: какие прочтения даёт OCR вместо кириллицы ———
    private val CLS: Map<Char, Set<Char>> = buildMap {
        for (c in 'а'..'я') if (c != 'ё') put(c, setOf(c))
        put('ё', setOf('е'))
        put('a', setOf('а', 'д', 'я')); put('e', setOf('е')); put('o', setOf('о'))
        put('0', setOf('о')); put('c', setOf('с', 'ц')); put('y', setOf('у', 'ч'))
        put('x', setOf('х', 'ж')); put('k', setOf('к', 'х')); put('h', setOf('н', 'х'))
        put('p', setOf('р')); put('t', setOf('т')); put('m', setOf('и', 'л'))
        put('i', setOf('и', 'у')); put('j', setOf('и')); put('u', setOf('д', 'и', 'ч'))
        put('d', setOf('д')); put('n', setOf('д', 'и', 'л', 'ц', 'п')); put('g', setOf('д'))
        put('l', setOf('л', 'ц', 'д')); put('b', setOf('в', 'ь', 'ы')); put('v', setOf('в', 'и'))
        put('3', setOf('з')); put('6', setOf('б')); put('4', setOf('ч'))
        put('s', setOf('с')); put('w', setOf('ш')); put('r', setOf('р')); put('f', setOf('ф'))
        put('z', setOf('з')); put('q', setOf('к')); put('9', setOf('9'))
    }

    private fun hasSub(text: String, phrase: String): Boolean {
        var i = 0
        for (c in text) {
            if (i == phrase.length) return true
            val set = CLS[c.lowercaseChar()] ?: continue
            if (set.contains(phrase[i])) i++
        }
        return i == phrase.length
    }

    // реальные начертания из OCR-лога
    private val OCHKI = listOf("oukm", "oykm", "oumk", "oymk", "очк", "оки ")
    private val DIL = listOf("annep", "aunep", "amnep", "anepa", "dil", "дил")
    private val KONCA = listOf("kona", "kohla", "kohua", "kohl", "kona", "конц")
    private val END_WORDS = listOf("bbimrpan", "blitp", "3abepu", "заверш", "eyë pa3", "eyё pa3")
    private val OUT_WORDS = listOf("mrpatb", "mrpaтb", "roulette", "roulett", "pyne", "slot ")

    private fun variantHit(s: String, variants: List<String>): Boolean {
        val n = s.lowercase()
        return variants.any { n.contains(it) }
    }

    private fun isOchki(t: String): Boolean {
        val n = t.lowercase()
        return OCHKI.any { n.contains(it) } || hasSub(t, "очи")
    }

    private fun isDil(t: String): Boolean {
        val n = t.lowercase()
        return DIL.any { n.contains(it) }
    }

    private fun isTurnRow(r: Row): Boolean =
        hasSub(r.text, "конц") || KONCA.any { r.n.contains(it) }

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
        zoneLast.clear()
        zoneEmpty.clear()
        zoneSeenAt.clear()
    }

    /**
     * Счёт карты по дельте очков зоны. Возвращает достоинства,
     * которые надо зачесть. Ранги-токены (если распознались) приоритетнее.
     */
    private fun deltaCards(id: String, score: Int?): List<Int> {
        val prev = zoneLast[id]
        if (score == null) return emptyList()
        if (prev == null) {
            zoneLast[id] = score
            return emptyList()
        }
        val d = score - prev
        zoneLast[id] = score
        return when {
            d == 0 -> emptyList()
            d in 1..10 -> listOf(if (d == 1) 11 else d)   // +1 — добавленный туз (в жёсткой сумме)
            d == 11 -> listOf(11)                          // +11 — добавленный туз (мягкая сумма)
            d in -8..-1 -> {                               // туз 11 → 1 и добавлена карта d+10
                listOf(-d + 10)
            }
            else -> {                                      // сброс суммы (новая раздача) или несколько карт
                if (d < 0) { zonesRec[id]?.clear(); roundNum++ }
                emptyList()
            }
        }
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

        // 1) исключаем само плавающее окно: координаты берутся с экрана и
        //    совпадают с буфером захвата при любом повороте
        val ovr = overlayRect
        if (ovr != null) toks.removeAll { ovr.contains(it.cx, it.cy) }
        // 2) страховка: служебные фразы окна не встречаются на столе
        val strip = listOf(
            "кадр", "опрос", "буфер", "интент", "svc", "туз", "помощник", "анализ",
            "запуск", "останови", "сохранит", "загрузки", "новая колода", "сброс",
            "жди", "счёт", "карт", "взять", "удвоит", "хватит", "ты:"
        )
        toks.removeAll { t ->
            strip.any { hasSub(t.t, it) || t.t.lowercase().contains(it) }
        }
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

        val allN = rows.joinToString(" ") { it.n }

        // — вне стола (лобби казино) —
        val out = variantHit(allN, OUT_WORDS)
        if (out) {
            StrategyEngine.resetShoe()
            resetZones()
            debug = "OUT | " + debug
            return TableState(null, false, false, null, false, false, "", null,
                "Вне стола — запусти блэкджек в Grand Mobile")
        }

        // — конец раздачи (экран результата) —
        val endRound = variantHit(allN, END_WORDS)

        // — ожидание ставок —
        val waiting = rows.any { hasSub(it.text, "став") && hasSub(it.text, "ожид") } ||
                rows.any { hasSub(it.text, "ставок") || it.n.contains("ctabok") } ||
                endRound

        if (waiting) {
            StrategyEngine.newRound()
            resetZones()
        }

        // — маркеры очков: токены, похожие на «Очки» —
        val markers = ArrayList<Marker>()
        for (t in toks) {
            if (!isOchki(t.t)) continue
            val isDealer = isDil(t.t) || toks.any { o ->
                o !== t && Math.abs(o.cy - t.cy) < band && o.cx >= t.cx &&
                        Math.abs(o.cx - t.cx) < w / 4 && isDil(o.t)
            }
            var score: Int? = null
            var numBottom = t.box.bottom
            val v = lastNum(t.t)
            if (v != null && v in 0..21) { score = v }
            if (score == null) {
                val near = toks.filter { o ->
                    o !== t && Regex("^\\d{1,2}[()|]?$").matches(o.t) &&
                            o.cy >= t.cy && o.cy < t.cy + (h * 0.08f).toInt() &&
                            Math.abs(o.cx - t.cx) < w * 0.08f
                }.minByOrNull { it.cy }
                if (near != null) {
                    val v2 = Regex("\\d{1,2}").find(near.t)?.value?.toIntOrNull()
                    if (v2 != null && v2 <= 21) { score = v2; numBottom = near.box.bottom }
                }
            }
            val nameTok = toks.filter { o ->
                o !== t && o.box.bottom < t.box.top &&
                        o.box.bottom > t.box.top - (h * 0.45f).toInt() &&
                        Math.abs(o.cx - t.cx) < w / 3 &&
                        o.t.length in 2..20 && !RANK_VALUES.containsKey(o.t) &&
                        !isOchki(o.t) && !isDil(o.t) && !hasSub(o.t, "своб") &&
                        !Regex("^[0-9()|:]+$").matches(o.t)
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
        val turnRow = rows.firstOrNull { isTurnRow(it) }
        val isDealerTurn = turnRow != null && (turnRow.n.contains("annep") ||
                hasSub(turnRow.text, "дил") || variantHit(turnRow.n, DIL))

        if (waiting) {
            debug = "WAIT | " + debug
            return TableState(null, false, false, null, false, true, "", null,
                "Ожидание ставок… · счёт: ${StrategyEngine.runningCount}")
        }

        val myTurn = when {
            endRound -> false
            turnRow == null || isDealerTurn || occupied.isEmpty() -> false
            occupied.size == 1 -> true
            else -> occupied.any {
                it.name != null && it.name.length >= 2 &&
                        similarName(turnRow.n, it.name)
            }
        }

        val mine = when {
            myTurn && turnRow != null ->
                occupied.firstOrNull {
                    it.name != null && it.name.length >= 2 &&
                            similarName(turnRow.n, it.name)
                } ?: occupied.firstOrNull()
            occupied.size == 1 -> occupied[0]
            else -> null
        }

        // — зона дилера —
        var dealerUp: Int? = null
        if (dealerM != null) {
            val dScore = dealerM.score
            val zoneTop = dealerM.numBottom + 5
            var zoneBottom = (h * 0.75f).toInt()
            if (turnRow != null && turnRow.top > zoneTop) {
                zoneBottom = minOf(zoneBottom, turnRow.top - 5)
            }
            if (zoneBottom > zoneTop) {
                val zoneH = zoneBottom - zoneTop
                val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
                val ranks = cardsInZone(toks, zoneTop, zoneTop + cut, dealerM.tok.cx, w / 5, w)
                feedCards("d", ranks)
                if (ranks.isEmpty() && zoneSeenAt["d"] == null) {
                    for (c in deltaCards("d", dScore)) StrategyEngine.countCard(c, "zd$roundNum:$c")
                }
                if (myTurn) dealerUp = dScore?.takeIf { it in 2..11 }
            }
        }

        // — зоны слотов —
        for (m in uniq) {
            if (m.isDealer) continue
            if (m.score == null || m.score <= 0) continue
            val zoneTop = if (m.nameBottom > 0) m.nameBottom + 10
            else m.tok.box.top - (h * 0.20f).toInt()
            val zoneBottom = m.tok.box.top - 5
            if (zoneBottom - zoneTop < (h * 0.05f)) continue
            val zoneH = zoneBottom - zoneTop
            val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
            val id = "s${m.tok.cx / 200}"
            val ranks = cardsInZone(toks, zoneTop, zoneTop + cut, m.tok.cx, w / 7, w)
            feedCards(id, ranks)
            if (ranks.isEmpty() && zoneSeenAt[id] == null) {
                for (c in deltaCards(id, m.score)) StrategyEngine.countCard(c, "z$id:$roundNum:$c")
            }
        }

        // — мои карты —
        var soft = false
        var canDouble = true
        var myCardsLine = ""
        var myCardsSum: Int? = null
        if (mine != null) {
            val zoneTop = if (mine.nameBottom > 0) mine.nameBottom + 10
            else mine.tok.box.top - (h * 0.20f).toInt()
            val zoneBottom = mine.tok.box.top - 5
            if (zoneBottom > zoneTop) {
                val zoneH = zoneBottom - zoneTop
                val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
                val ranks = cardsInZone(toks, zoneTop, zoneTop + cut, mine.tok.cx, w / 7, w)
                if (ranks.isNotEmpty()) {
                    myCardsLine = ranks.joinToString(" ") { if (it == 11) "A" else it.toString() }
                    val (sum, s2) = cardSum(ranks)
                    myCardsSum = sum
                    soft = s2
                    canDouble = ranks.size == 2
                }
            }
        }

        val myScore = mine?.score

        val detail = when {
            !myTurn -> "Ход дилера/других · счёт: ${StrategyEngine.runningCount}"
            myScore == null || dealerUp == null ->
                "нет данных (счёт ${StrategyEngine.runningCount})"
            else -> {
                val bet = StrategyEngine.betSuggestion()
                "ты: $myScore · дилер: $dealerUp · счёт: ${StrategyEngine.runningCount}" +
                        (bet?.let { " · ставка: $it" } ?: "")
            }
        }

        return TableState(myScore, soft, canDouble, dealerUp, myTurn, false, myCardsLine, myCardsSum, detail)
    }

    private fun similarName(rowN: String, name: String): Boolean {
        fun f(s: String) = s.lowercase()
            .filter { it.isLetterOrDigit() }
            .replace("0", "o")
        val a = f(rowN); val b = f(name)
        return a.contains(b) || (b.length >= 4 && a.contains(b.substring(0, b.length - 1)))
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

    private fun feedCards(id: String, cards: List<Int>) {
        if (cards.isNotEmpty()) {
            zoneSeenAt[id] = frames
            val rec = zonesRec.getOrPut(id) { HashMap() }
            val cur = HashMap<Int, Int>()
            for (r in cards) cur.merge(r, 1, Int::plus)
            for ((r, c) in cur) {
                val prev = rec[r] ?: 0
                if (c > prev) {
                    for (k in prev until c) {
                        StrategyEngine.countCard(r, "z$id:rd$roundNum:$r:$k")
                    }
                    rec[r] = c
                }
            }
            return
        }
        val e = (zoneEmpty[id] ?: 0) + 1
        zoneEmpty[id] = e
        if (e >= 6) { zonesRec[id]?.clear(); roundNum++ }
    }
}
