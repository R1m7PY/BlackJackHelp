package com.grand.blackjackhelper

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * v1.8.3 Разбор кадра (по фактическому OCR-логу за столом).
 * - Метка «Очки» у нужного слота может не читаться — счёт ищется по цифровому
 *   токену под якорем (имя игрока или «Очки» соседней зоны).
 * - Строка хода сливается с «Очки» боковых слотов; «дил» сверяется только по
 *   точным начертаниям (annep/aunep/amnep/awanepa/dil/дил), hasSub убран —
 *   иначе A→д,N→и,L→л дают ложное «дил» в любой строке.
 * - Зум-OCR: зона дилера и зона моего слота вырезаются и увеличиваются ×3 —
 *   на полном кадре счёт дилера и ранги карт не читаются, в кропе читаются.
 * - Счёт Hi-Lo ведётся только по распознанным рангам через [CardTracker].
 *   Дельта очков больше не используется: она не различает добор и понижение
 *   туза, пропускает карту при неизменной сумме и могла считать одну карту
 *   дважды (сначала по дельте, потом по рангу).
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
        val detail: String,
        val partialLabel: String? = null
    )

    private data class Tok(val t: String, val cx: Int, val cy: Int, val box: Rect, val zoom: Boolean = false)
    private data class Row(val text: String, val n: String, val cx: Int, val top: Int, val bottom: Int)
    private data class Anchor(
        val cx: Int, val topY: Int, val isDealer: Boolean,
        val marker: Boolean, val name: String?
    )
    private data class Slot(val a: Anchor, val score: Int?, val numBottom: Int)

    private val RANK_VALUES = mapOf(
        "2" to 2, "3" to 3, "4" to 4, "5" to 5, "6" to 6, "7" to 7, "8" to 8, "9" to 9,
        "10" to 10, "J" to 10, "Q" to 10, "K" to 10, "A" to 11
    )

    private val cardTracker = CardTracker()
    private val countLock = Any()
    private val resetEpoch = AtomicLong()
    private var cropMs = 0L

    fun cardSum(cards: List<Int>): Pair<Int, Boolean> {
        var total = 0; var aces = 0
        for (r in cards) { total += r; if (r == 11) aces++ }
        while (total > 21 && aces > 0) { total -= 10; aces-- }
        return total to (aces > 0)
    }

    private fun norm(s: String): String {
        val nfd = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
        return nfd.lowercase()
            .replace(Regex("\\p{Mn}+"), "")   // диакритика: KOHĻa -> kohla
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private val CLS: Map<Char, Set<Char>> = buildMap {
        for (c in 'а'..'я') if (c != 'ё') put(c, setOf(c))
        put('ё', setOf('е'))
        put('a', setOf('а', 'д', 'я')); put('e', setOf('е')); put('o', setOf('о'))
        put('0', setOf('о')); put('c', setOf('с', 'ц')); put('y', setOf('у', 'ч'))
        put('x', setOf('х', 'ж')); put('k', setOf('к', 'х', 'ж')); put('h', setOf('н', 'х'))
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

    private val OCHKI = listOf("oukm", "oykm", "oumk", "oymk", "очк")
    private val DIL = listOf(
        "annep", "aunep", "amnep", "anepa", "awanepa", "awamepa",
        "amnnepa", "awnnepa", "annepa", "dil", "дил"
    )
    private val KONCA = listOf(
        "kona", "kohla", "kohua", "kohl", "konhu", "kohya", "koha", "конц"
    )
    private val END_WORDS = listOf("bbimrpan", "blitp", "3abepu", "заверш", "eyë pa3", "eyё pa3")
    private val OUT_WORDS = listOf("mrpatb", "mrpaтb", "roulette", "roulett", "pyne", "slot ")
    private val STAV = listOf("ctabok", "ctabka", "ctab", "став")

    private fun variantHit(s: String, variants: List<String>): Boolean {
        val n = s.lowercase()
        return variants.any { n.contains(it) }
    }

    private fun isOchki(t: String): Boolean =
        variantHit(t, OCHKI) || hasSub(t, "очи")

    private fun isDil(t: String): Boolean = variantHit(t, DIL)

    private fun isTurnRow(r: Row): Boolean =
        hasSub(r.text, "конц") || KONCA.any { r.n.contains(it) }

    private fun lastNum(s: String): Int? {
        val cleaned = s.replace(Regex("\\d{1,2}\\s*:\\s*\\d{2}"), " ")
        return Regex("\\d{1,2}").findAll(cleaned).lastOrNull()?.value?.toIntOrNull()
    }

    private val numScoreRe = Regex("^\\d{1,2}[()|]?$")
    private val timerRe = Regex("^\\d{1,2}:\\d{2}$")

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
        if (cropMs > 0) b.append(" · зум ").append(cropMs).append("мс")
        if (svcStart.isNotEmpty()) {
            b.append("\nsvc: ").append(svcStart)
            if (intentState.isNotEmpty()) b.append(" · ").append(intentState)
        }
        if (lastError.isNotEmpty()) b.append("\n").append(lastError.take(80))
        return b.toString()
    }

    /**
     * Сброс шуза по кнопке «Новая колода». Вызывается из UI, поэтому
     * синхронизируется с анализатором: кадр, который уже обрабатывался,
     * не сможет добавить карты после сброса (см. resetEpoch).
     */
    fun resetShoeAndTracker() {
        synchronized(countLock) {
            resetEpoch.incrementAndGet()
            cardTracker.resetShoe()
            StrategyEngine.resetShoe()
        }
    }

    /** Новый раунд: карты прошлого раунда больше не должны попадать в счёт. */
    private fun startRoundTracking(epoch: Long) {
        synchronized(countLock) {
            if (epoch != resetEpoch.get()) return
            cardTracker.newRound()
            StrategyEngine.newRound()
        }
    }

    /** Выход в лобби/рулетку: счёт колоды начинается заново. */
    private fun resetShoeTracking(epoch: Long) {
        synchronized(countLock) {
            if (epoch != resetEpoch.get()) return
            cardTracker.resetShoe()
            StrategyEngine.resetShoe()
        }
    }

    /**
     * Учитывает только реально распознанные ранги. Если кадр обрабатывался
     * до нажатия «Новая колода», его результат после сброса игнорируется.
     */
    private fun countObserved(epoch: Long, zoneId: String, ranks: List<Int>) {
        if (ranks.isEmpty()) return
        synchronized(countLock) {
            if (epoch != resetEpoch.get()) return
            for (card in cardTracker.observe(zoneId, ranks)) {
                StrategyEngine.countCard(card.rank, card.id)
            }
        }
    }

    // кроп + увеличение и OCR; токены в координатах полного кадра
    private suspend fun ocrCrop(src: Bitmap, r: Rect, scale: Int, tag: String): List<Tok> {
        val t0 = System.currentTimeMillis()
        val res = try {
            val l = r.left.coerceIn(0, src.width - 2)
            val t = r.top.coerceIn(0, src.height - 2)
            val cw = Math.min(r.width(), src.width - l).coerceAtLeast(2)
            val ch = Math.min(r.height(), src.height - t).coerceAtLeast(2)
            val m = Matrix()
            m.postScale(scale.toFloat(), scale.toFloat())
            val bm = Bitmap.createBitmap(src, l, t, cw, ch, m, true)
            val ocr = withTimeoutOrNull(3000) {
                recognizer.process(InputImage.fromBitmap(bm, 0)).await()
            }
            bm.recycle()
            if (ocr == null) emptyList() else {
                val out = ArrayList<Tok>()
                for (b in ocr.textBlocks) for (ln in b.lines) for (e in ln.elements) {
                    val bb = e.boundingBox ?: continue
                    val s = e.text.trim()
                    if (s.isEmpty()) continue
                    out.add(Tok(s, l + bb.centerX() / scale, t + bb.centerY() / scale,
                        Rect(l + bb.left / scale, t + bb.top / scale,
                            l + bb.right / scale, t + bb.bottom / scale), true))
                }
                out
            }
        } catch (e: Exception) {
            lastError = "зум $tag: " + (e.message ?: e.javaClass.simpleName)
            emptyList()
        }
        cropMs = System.currentTimeMillis() - t0
        return res
    }

    suspend fun analyze(src: Bitmap, overlayRect: Rect?): TableState {
        frames++
        val epoch = resetEpoch.get()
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
                    val t = e.text.trim()
                    if (t.isEmpty()) continue
                    toks.add(Tok(t, bb.centerX(), bb.centerY(), bb))
                }
            }
        }

        // 1) исключаем само плавающее окно (координаты с экрана)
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
        val band = (h * 0.035f).toInt().coerceAtLeast(24)

        fun buildRows(list: List<Tok>): List<Row> {
            val sorted = list.sortedBy { it.cy }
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
            return rows
        }

        var rows = buildRows(toks)

        // — вне стола (лобби/экран ставки) —
        val allN0 = rows.joinToString(" ") { it.n }
        if (variantHit(allN0, OUT_WORDS)) {
            resetShoeTracking(epoch)
            debug = "OUT | " + rows.take(8).joinToString(" | ") { it.n.take(12) }
            return TableState(null, false, false, null, false, false, "", null,
                "Вне стола — запусти блэкджек в Grand Mobile")
        }

        // — конец раздачи (экран результата) —
        val endRound = variantHit(allN0, END_WORDS)

        // — ожидание ставок: только строки ниже шапки (в шапке всегда есть «Текущая ставка») —
        val headerLimit = (h * 0.15f).toInt()
        val waiting = endRound ||
                rows.any { r -> r.top > headerLimit && STAV.any { r.n.contains(it) } } ||
                allN0.contains("okvaahve")

        if (waiting) {
            startRoundTracking(epoch)
            debug = "WAIT | " + rows.take(8).joinToString(" | ") { it.n.take(12) }
            synchronized(dumpLog) {
                dumpLog.add(
                    "=== кадр $frames · буфер ${w}x$h · WAIT ===\n" +
                            rows.joinToString("\n") { "строка y${it.top}..${it.bottom} x${it.cx}: ${it.text}" } +
                            "\nэлементы:\n" + toks.joinToString("\n") {
                                "«${it.t}» @${it.cx},${it.cy} [${it.box.left},${it.box.top},${it.box.right},${it.box.bottom}]"
                            }
                )
                while (dumpLog.size > 30) dumpLog.removeAt(0)
            }
            return TableState(null, false, false, null, false, true, "", null,
                "Ожидание ставок… · счёт: ${StrategyEngine.runningCount}")
        }

        // — якоря зон —
        val nameToks = toks.filter {
            it.t.length in 2..12 && Regex("^[A-Za-zА-Яа-я_]+$").matches(it.t) &&
                    !isOchki(it.t) && !isDil(it.t) && !hasSub(it.t, "своб") &&
                    it.cy > h * 0.16f && it.cy < h * 0.82f
        }
        val anchors = ArrayList<Anchor>()
        val usedName = HashSet<Tok>()
        for (t in nameToks.sortedBy { it.cy }) {
            if (t in usedName) continue
            usedName.add(t)
            val near = nameToks.filter { o ->
                o !== t && !usedName.contains(o) &&
                        Math.abs(o.cy - t.cy) < 20 && Math.abs(o.cx - t.cx) < 120
            }
            for (o in near) usedName.add(o)
            val all = (near + t).sortedBy { it.cx }
            val nm = all.joinToString("_") { it.t }.filter { it.isLetterOrDigit() || it == '_' }
            anchors.add(Anchor(all.map { it.cx }.average().toInt(), all.minOf { it.box.bottom }, false, false, nm))
        }
        for (t in toks) {
            if (!isOchki(t.t)) continue
            val isDealer = isDil(t.t) || toks.any { o ->
                o !== t && Math.abs(o.cy - t.cy) < 80 && o.cx >= t.cx - 10 &&
                        Math.abs(o.cx - t.cx) < w / 4 && isDil(o.t)
            }
            anchors.add(Anchor(t.cx, t.box.bottom, isDealer, true, null))
        }

        val dealerA0 = anchors.filter { it.isDealer }.minByOrNull { it.topY }
        val dealerCx = dealerA0?.cx ?: 0
        val turnRow0 = rows.firstOrNull { isTurnRow(it) }
        val zoneBottomY = turnRow0?.top ?: (h * 0.72f).toInt()

        // счёт под якорем: у маркера — окно сразу под меткой,
        // у имени — самый нижний числовой токен до строки хода
        fun scoreUnder(a: Anchor): Pair<Int?, Int> {
            val yFrom = if (a.marker) a.topY - 10 else a.topY - 60
            val yTo = if (a.marker) a.topY + 80 else zoneBottomY
            val cand = toks.filter { o ->
                numScoreRe.matches(o.t) && !timerRe.matches(o.t) &&
                        o.cx > a.cx - 110 && o.cx < a.cx + 110 &&
                        o.cy >= yFrom && o.cy <= yTo
            }
            val pick = if (a.marker) cand.minByOrNull { it.cy } else cand.maxByOrNull { it.cy }
            val sc = pick?.let { c ->
                val v = lastNum(c.t)
                if (v != null && v in 0..21) v else null
            }
            return sc to (pick?.box?.bottom ?: 0)
        }

        var dealerScore: Int? = null
        var dealerNumBottom = 0
        if (dealerA0 != null) {
            val (sc0, nb0) = scoreUnder(dealerA0)
            dealerScore = sc0; dealerNumBottom = nb0
        }

        // Ранги дилера в текущем кадре. Нужны и для решения, и для зум-OCR:
        // если счёт прочитан, а ранги нет, зона всё равно увеличивается.
        fun dealerRanksNow(): List<Int> {
            val a = dealerA0 ?: return emptyList()
            val zoneTop = a.topY - 10
            if (zoneBottomY <= zoneTop) return emptyList()
            val zoneH = zoneBottomY - zoneTop
            val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
            val rankTop = maxOf(zoneTop, dealerNumBottom + 8)
            return cardsInZone(toks, rankTop, zoneTop + cut, a.cx, w / 5, w)
        }

        // зум-OCR: дилер без счёта/рангов; слот-имя без счёта/рангов
        suspend fun zoomZones(dealerA: Anchor?, myA: Anchor?) {
            val jobs = ArrayList<suspend () -> List<Tok>>()
            if (dealerA != null) {
                val r = Rect(dealerA.cx - 270, (dealerA.topY - 120).coerceAtLeast(0),
                    dealerA.cx + 270, zoneBottomY.coerceAtLeast(dealerA.topY + 60))
                if (r.width() > 20 && r.height() > 20) jobs.add { ocrCrop(src, r, 3, "дилер") }
            }
            if (myA != null) {
                val r = Rect(myA.cx - 270, (myA.topY - 60).coerceAtLeast(0),
                    myA.cx + 270, zoneBottomY.coerceAtLeast(myA.topY + 60))
                if (r.width() > 20 && r.height() > 20) jobs.add { ocrCrop(src, r, 3, "слот") }
            }
            if (jobs.isEmpty()) return
            val results = coroutineScope { jobs.map { async { it() } }.awaitAll() }
            for (extra in results) {
                for (t in extra) {
                    if (toks.any { o -> Math.abs(o.cx - t.cx) < 40 && Math.abs(o.cy - t.cy) < 40 }) continue
                    toks.add(t)
                }
            }
        }

        val myNameAnchor = anchors.firstOrNull {
            !it.isDealer && it.name != null && it.topY < zoneBottomY - 80 &&
                    similarName(it.name, "maxito")
        }
        cropMs = 0
        if (dealerA0 != null && (dealerScore == null || dealerRanksNow().isEmpty())) {
            zoomZones(dealerA0, null)
            val (sc0, nb0) = scoreUnder(dealerA0)
            dealerScore = sc0; dealerNumBottom = nb0
        }
        if (myNameAnchor != null) {
            val (myScore0, myNumBottom0) = scoreUnder(myNameAnchor)
            val myZoneTop = myNameAnchor.topY - 60
            val myZoneBottom = myNumBottom0 + 5
            val myRanks = if (myZoneBottom > myZoneTop) {
                val zoneH = myZoneBottom - myZoneTop
                val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
                cardsInZone(toks, myZoneTop, myZoneTop + cut, myNameAnchor.cx, w / 7, w)
            } else emptyList()
            if (myScore0 == null || myRanks.isEmpty()) {
                zoomZones(null, myNameAnchor)
            }
        }
        rows = buildRows(toks)

        // — пересчёт счётов по якорям (включая зум-токены) —
        val slots = ArrayList<Slot>()
        for (a in anchors.filter { !it.isDealer }) {
            if (Math.abs(a.cx - dealerCx) < w * 0.1f) continue
            val (sc, nb) = scoreUnder(a)
            slots.add(Slot(a, sc, nb))
        }
        val occupied = slots.filter { s ->
            val sc = s.score
            sc != null && sc > 0
        }

        val turnRow = rows.firstOrNull { isTurnRow(it) }
        val isDealerTurn = turnRow != null && variantHit(turnRow.n, DIL)

        debug = (if (dealerScore == null) "D? | " else "") +
                rows.take(8).joinToString(" | ") { it.n.take(12) }
        synchronized(dumpLog) {
            dumpLog.add(
                "=== кадр $frames · буфер ${w}x$h · зум ${cropMs}мс · D=$dealerScore ===\n" +
                        rows.joinToString("\n") { "строка y${it.top}..${it.bottom} x${it.cx}: ${it.text}" } +
                        "\nэлементы:\n" + toks.joinToString("\n") {
                            val z = if (it.zoom) " зум" else ""
                            "«${it.t}» @${it.cx},${it.cy} [${it.box.left},${it.box.top},${it.box.right},${it.box.bottom}]$z"
                        }
            )
            while (dumpLog.size > 30) dumpLog.removeAt(0)
        }

        val myTurn = when {
            endRound -> false
            turnRow == null || isDealerTurn || occupied.isEmpty() -> false
            occupied.size == 1 -> true
            else -> occupied.any { o ->
                val nm = o.a.name
                nm != null && nm.length >= 2 && similarName(turnRow.n, nm)
            }
        }

        val mine: Slot? = when {
            myTurn && turnRow != null -> occupied.firstOrNull { o ->
                val nm = o.a.name
                nm != null && nm.length >= 2 && similarName(turnRow.n, nm)
            } ?: occupied.firstOrNull()
            occupied.size == 1 -> occupied[0]
            else -> null
        }

        // — зона дилера: счёт и ранги —
        var dealerUp: Int? = null
        if (dealerA0 != null) {
            val ranks = dealerRanksNow()
            countObserved(epoch, "d", ranks)
            if (myTurn) {
                dealerUp = dealerScore?.takeIf { it in 2..11 }
                if (dealerUp == null && ranks.size == 1) {
                    // открытая карта дилера — единственная видимая карта
                    dealerUp = ranks[0].coerceAtMost(11)
                }
            }
        }

        // — зоны слотов —
        for (s in slots) {
            val sc = s.score ?: continue
            if (sc <= 0) continue
            val id = "s${s.a.cx / 250}"
            val zoneTop = if (s.a.marker) s.a.topY - (h * 0.10f).toInt() else s.a.topY - 60
            val zoneBottom = s.numBottom + 5
            if (zoneBottom - zoneTop < (h * 0.05f)) continue
            val zoneH = zoneBottom - zoneTop
            val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
            val ranks = cardsInZone(toks, zoneTop, zoneTop + cut, s.a.cx, w / 7, w)
            countObserved(epoch, id, ranks)
        }

        // — мои карты —
        var soft = false
        var canDouble = true
        var myCardsLine = ""
        var myCardsSum: Int? = null
        val mineSlot = mine
        if (mineSlot != null) {
            val zoneTop = if (mineSlot.a.marker) mineSlot.a.topY - (h * 0.10f).toInt() else mineSlot.a.topY - 60
            val zoneBottom = mineSlot.numBottom + 5
            if (zoneBottom > zoneTop) {
                val zoneH = zoneBottom - zoneTop
                val cut = minOf((zoneH * 0.55f).toInt(), (h * 0.13f).toInt())
                val ranks = cardsInZone(toks, zoneTop, zoneTop + cut, mineSlot.a.cx, w / 7, w)
                if (ranks.isNotEmpty()) {
                    myCardsLine = ranks.joinToString(" ") { if (it == 11) "A" else it.toString() }
                    val (sum, s2) = cardSum(ranks)
                    myCardsSum = sum
                    soft = s2
                    canDouble = ranks.size == 2
                }
            }
        }

        val myScore = mineSlot?.score

        val detail = when {
            !myTurn -> "Ход дилера/других · счёт: ${StrategyEngine.runningCount}"
            myScore == null -> "нет счёта · счёт: ${StrategyEngine.runningCount}"
            dealerUp == null -> "дилер не читается · счёт: " + StrategyEngine.runningCount
            else -> {
                val d = StrategyEngine.decide(myScore, soft, canDouble, dealerUp)
                val bet = StrategyEngine.betSuggestion()
                d.label + " · ты: $myScore · дилер: $dealerUp · счёт: ${StrategyEngine.runningCount}" +
                        (bet?.let { " · ставка: $it" } ?: "")
            }
        }

        val partialLabel = if (myTurn && myScore != null && dealerUp == null) {
            StrategyEngine.decideNoDealer(myScore, soft, canDouble)?.label
        } else null
        return TableState(myScore, soft, canDouble, dealerUp, myTurn, false,
            myCardsLine, myCardsSum, detail, partialLabel)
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
            if (out.isNotEmpty() && t.cx - lastCx < gap) continue
            out.add(RANK_VALUES[t.t]!!)
            lastCx = t.cx
        }
        return out
    }
}
