package com.grand.blackjackhelper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Счёт не должен зависеть от дельты очков: единственный источник карт — ранги,
 * прочитанные OCR. Тесты фиксируют ситуации, в которых старый дельта-механизм
 * ошибался (A+6+9, две одинаковые карты, временная пропажа карт).
 */
class CardTrackerTest {

    private val tracker = CardTracker()

    @Test
    fun `ace demotion does not invent a card`() {
        // A + 6, затем пришла 9. Сумма 17 -> 16, но добавлена именно девятка.
        assertEquals(
            setOf(11, 6),
            tracker.observe("s1", listOf(11, 6)).map { it.rank }.toSet()
        )
        assertEquals(
            listOf(9),
            tracker.observe("s1", listOf(11, 6, 9)).map { it.rank }
        )
    }

    @Test
    fun `card that does not change the total is still counted`() {
        // A + 6 + 10: сумма остаётся 17, но десятка должна попасть в счёт.
        tracker.observe("s1", listOf(11, 6))
        assertEquals(
            listOf(10),
            tracker.observe("s1", listOf(11, 6, 10)).map { it.rank }
        )
    }

    @Test
    fun `two cards of the same rank in one round are counted twice`() {
        assertEquals(
            listOf(7, 7),
            tracker.observe("s1", listOf(7, 7)).map { it.rank }
        )
        // На следующем кадре те же две семёрки — новых карт нет.
        assertTrue(tracker.observe("s1", listOf(7, 7)).isEmpty())
    }

    @Test
    fun `temporarily missing cards are not counted again`() {
        tracker.observe("s1", listOf(10, 7))
        tracker.observe("s1", emptyList())
        assertTrue(tracker.observe("s1", listOf(10, 7)).isEmpty())
    }

    @Test
    fun `new card after a missed frame is counted once`() {
        tracker.observe("s1", listOf(10))
        tracker.observe("s1", emptyList())
        assertEquals(
            listOf(7),
            tracker.observe("s1", listOf(10, 7)).map { it.rank }
        )
        assertTrue(tracker.observe("s1", listOf(10, 7)).isEmpty())
    }

    @Test
    fun `ocr missing some cards does not lower the high-water mark`() {
        tracker.observe("s1", listOf(2, 2, 3))
        // OCR увидел только одну из двух двоек — это не повод считать заново.
        assertTrue(tracker.observe("s1", listOf(2, 3)).isEmpty())
        // Снова видны две двойки — новых карт всё ещё нет.
        assertTrue(tracker.observe("s1", listOf(2, 2, 3)).isEmpty())
        // Появилась третья двойка — вот её и считаем.
        assertEquals(
            listOf(2),
            tracker.observe("s1", listOf(2, 2, 2, 3)).map { it.rank }
        )
    }

    @Test
    fun `new round clears only per-round ledger`() {
        tracker.observe("s1", listOf(10))
        tracker.newRound()
        assertEquals(
            listOf(10),
            tracker.observe("s1", listOf(10)).map { it.rank }
        )
    }

    @Test
    fun `shoe reset clears ledger`() {
        tracker.observe("s1", listOf(5))
        tracker.resetShoe()
        assertEquals(
            listOf(5),
            tracker.observe("s1", listOf(5)).map { it.rank }
        )
    }

    @Test
    fun `different zones do not interfere`() {
        tracker.observe("s1", listOf(10))
        tracker.observe("d", listOf(10))
        assertTrue(tracker.observe("s1", listOf(10)).isEmpty())
        assertTrue(tracker.observe("d", listOf(10)).isEmpty())
        assertEquals(
            listOf(4),
            tracker.observe("d", listOf(10, 4)).map { it.rank }
        )
    }

    @Test
    fun `every counted card gets a unique id`() {
        val first = tracker.observe("s1", listOf(7, 7)).map { it.id }
        val second = tracker.observe("d", listOf(7)).map { it.id }
        assertEquals(3, (first + second).toSet().size)
    }
}
