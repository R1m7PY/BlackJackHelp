package com.grand.blackjackhelper

/**
 * Учёт видимых карт по зонам.
 *
 * Счёт ведётся только по распознанным рангам: сумма очков из UI не используется
 * для «угадывания» карт. Для каждой зоны запоминается максимальное количество
 * карт каждого достоинства, которое уже удалось увидеть в текущем раунде.
 * Поэтому:
 *  - две одинаковые карты (например, 7 и 7) считаются дважды;
 *  - пропавшая на пару кадров карта при следующем появлении не считается заново;
 *  - пустой список рангов не очищает уже учтённые карты;
 *  - сброс происходит только при новом раунде или новом шузе.
 */
class CardTracker {

    data class NewCard(val zoneId: String, val rank: Int, val id: String)

    private val seenByZone = HashMap<String, HashMap<Int, Int>>()
    private var nextCardId = 0L

    /**
     * Возвращает только карты, которые появились в зоне впервые за раунд.
     * Если OCR на кадре не увидел какие-то карты, высокие отметки не снижаются.
     */
    fun observe(zoneId: String, ranks: List<Int>): List<NewCard> {
        if (ranks.isEmpty()) return emptyList()

        val counts = HashMap<Int, Int>()
        for (rank in ranks) counts[rank] = (counts[rank] ?: 0) + 1

        val seen = seenByZone.getOrPut(zoneId) { HashMap() }
        val out = ArrayList<NewCard>()
        for ((rank, count) in counts) {
            val previous = seen[rank] ?: 0
            if (count > previous) {
                repeat(count - previous) {
                    out.add(NewCard(zoneId, rank, "zone:$zoneId:card:${nextCardId++}"))
                }
                seen[rank] = count
            }
        }
        return out
    }

    fun newRound() {
        seenByZone.clear()
    }

    fun resetShoe() {
        seenByZone.clear()
        nextCardId = 0L
    }
}
