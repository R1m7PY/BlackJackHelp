package com.grand.blackjackhelper

/**
 * Движок помощника: базовая стратегия (S17, без сплитов) + счёт Hi-Lo.
 */
object StrategyEngine {

    @Volatile var runningCount = 0
    @Volatile var seen = 0
    @Volatile var bank = 0f
    @Volatile var decks = 6

    private val seenThisRound = HashSet<String>()

    fun hiLo(rank: Int): Int = when {
        rank in 2..7 -> 1
        rank in 8..9 -> 0
        else -> -1
    }

    @Synchronized
    fun configure(bank: Float, decks: Int) {
        this.bank = bank
        this.decks = decks
    }

    @Synchronized
    fun countCard(rank: Int, key: String): Boolean {
        if (!seenThisRound.add(key)) return false
        runningCount += hiLo(rank)
        seen++
        return true
    }

    @Synchronized
    fun newRound() { seenThisRound.clear() }

    @Synchronized
    fun resetShoe() {
        runningCount = 0; seen = 0; seenThisRound.clear()
    }

    @Synchronized
    fun trueCount(): Float {
        if (seen <= 0) return 0f
        val decksLeft = ((decks * 52 - seen) / 52f).coerceAtLeast(0.5f)
        return runningCount / decksLeft
    }

    @Synchronized
    fun betSuggestion(): Int? {
        if (bank <= 0) return null
        var bet = (bank * 0.02f).toInt() / 50 * 50
        if (bet < 50) bet = 50
        val tc = trueCount()
        if (tc >= 1f) bet = (bet * tc.coerceAtMost(5f)).toInt() / 50 * 50
        val cap = (bank * 0.10f).toInt() / 50 * 50
        if (cap >= 50) bet = bet.coerceAtMost(cap)
        return bet
    }

    enum class Action { HIT, STAND, DOUBLE, BJ }

    data class Decision(val action: Action, val why: String) {
        val label: String
            get() = when (action) {
                Action.HIT -> "ВЗЯТЬ"
                Action.STAND -> "ХВАТИТЬ"
                Action.DOUBLE -> "УДВОИТЬ"
                Action.BJ -> "БЛЭКДЖЕК!"
            }
    }

    /**
     * Подсказка, когда открытая карта дилера не распознана.
     * Возвращает решение только если оно не зависит от карты дилера:
     * жёсткие ≤ 11 — брать, жёсткие ≥ 17 и мягкие ≥ 19 — хватить.
     * 12–16 жёсткие и мягкая 18 без дилера определить нельзя.
     */
    fun decideNoDealer(total: Int, soft: Boolean, canDouble: Boolean): Decision? {
        if (total > 21) return Decision(Action.STAND, "Перебор")
        if (total == 21) return Decision(Action.BJ, "21 — остановись, жди выплаты")
        return if (soft) {
            when {
                total >= 19 -> Decision(Action.STAND, "Мягкие $total (дилер не читается)")
                total <= 17 -> Decision(Action.HIT, "Мягкие $total (дилер не читается)")
                else -> null
            }
        } else when {
            total >= 17 -> Decision(Action.STAND, "Жёсткие $total (дилер не читается)")
            total <= 11 -> Decision(Action.HIT, "Жёсткие $total (дилер не читается)")
            else -> null
        }
    }

    fun decide(myScore: Int, soft: Boolean, canDouble: Boolean, dealer: Int): Decision {
        if (myScore > 21) return Decision(Action.STAND, "Перебор")
        if (myScore == 21) return Decision(Action.BJ, "21 — остановись, жди выплаты")
        val d = dealer
        if (soft) {
            if (myScore >= 19) return Decision(Action.STAND, "Мягкие $myScore")
            if (myScore == 18) {
                return when {
                    d in 3..6 && canDouble -> Decision(Action.DOUBLE, "Мягкая 18 против $d")
                    d in 2..8 -> Decision(Action.STAND, "Мягкая 18 против $d")
                    else -> Decision(Action.HIT, "Мягкая 18 против $d")
                }
            }
            if (myScore == 17 && d in 3..6)
                return if (canDouble) Decision(Action.DOUBLE, "Мягкая 17 против $d")
                else Decision(Action.HIT, "Мягкая 17 против $d")
            if (myScore in 15..16 && d in 4..6)
                return if (canDouble) Decision(Action.DOUBLE, "Мягкие $myScore против $d")
                else Decision(Action.HIT, "Мягкие $myScore против $d")
            if (myScore in 13..14 && d in 5..6)
                return if (canDouble) Decision(Action.DOUBLE, "Мягкие $myScore против $d")
                else Decision(Action.HIT, "Мягкие $myScore против $d")
            return Decision(Action.HIT, "Мягкие $myScore")
        }
        if (myScore >= 17) return Decision(Action.STAND, "Жёсткие $myScore")
        if (myScore >= 13)
            return if (d in 2..6) Decision(Action.STAND, "Жёсткие $myScore против $d")
            else Decision(Action.HIT, "Жёсткие $myScore против $d")
        if (myScore == 12)
            return if (d in 4..6) Decision(Action.STAND, "Жёсткие 12 против $d")
            else Decision(Action.HIT, "Жёсткие 12 против $d")
        if (myScore == 11)
            return if (canDouble && d <= 9) Decision(Action.DOUBLE, "11 — сильная позиция")
            else Decision(Action.HIT, "11 против $d")
        if (myScore == 10)
            return if (canDouble && d in 2..9) Decision(Action.DOUBLE, "10 против $d")
            else Decision(Action.HIT, "10 против $d")
        if (myScore == 9)
            return if (canDouble && d in 3..6) Decision(Action.DOUBLE, "9 против $d")
            else Decision(Action.HIT, "9 против $d")
        return Decision(Action.HIT, "Жёсткие $myScore")
    }
}
