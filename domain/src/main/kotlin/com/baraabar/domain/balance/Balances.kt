package com.baraabar.domain.balance

import com.baraabar.domain.expense.Settlement
import com.baraabar.domain.id.MemberId

/** [from] owes [to] [amountMinor] (always positive). */
data class Debt(val from: MemberId, val to: MemberId, val amountMinor: Long) {
    init {
        require(amountMinor > 0) { "Debt amount must be positive" }
        require(from != to) { "A member can't owe themselves" }
    }
}

/**
 * The money effect of one expense: what each member paid and owes. Projection
 * builds these from valid, non-deleted expenses only.
 */
data class ExpenseEffect(val paid: Map<MemberId, Long>, val owed: Map<MemberId, Long>)

/**
 * Balances are always **computed from history**, never stored as the source
 * of truth.
 *
 * Sign convention: a positive balance means the group owes this member, and a
 * negative balance means this member owes the group.
 */
object Balances {

    /**
     * Net balance per member: everything paid, minus everything owed, plus
     * settlements sent, minus settlements received. The result has an entry for
     * every member in [members], plus anyone else the history mentions.
     * The values always add up to zero.
     */
    fun net(
        members: Collection<MemberId>,
        expenses: Collection<ExpenseEffect>,
        settlements: Collection<Settlement>,
    ): Map<MemberId, Long> {
        val balance = sortedMapOf<MemberId, Long>()
        members.forEach { balance[it] = 0L }
        fun add(member: MemberId, delta: Long) {
            balance[member] = Math.addExact(balance[member] ?: 0L, delta)
        }
        for (effect in expenses) {
            effect.paid.forEach { (m, v) -> add(m, v) }
            effect.owed.forEach { (m, v) -> add(m, -v) }
        }
        for (s in settlements) {
            // The payer has paid back some of what they owed, so their balance
            // goes up and the receiver's goes down.
            add(s.from, s.amountMinor)
            add(s.to, -s.amountMinor)
        }
        return balance
    }

    /**
     * "Who owes whom" without simplification: for each pair of people, the net
     * amount one owes the other.
     *
     * Each expense is reduced to per-member positions (paid − owed). Members
     * who owe are then matched to members who are owed, both in member-ID
     * order, and each is paid as much as fits. Because it uses whole positions
     * instead of proportional shares, it never rounds. So a member's incoming
     * minus outgoing debts equals their [net] balance **exactly**. For an
     * expense with one payer, the result is simply "each participant owes the
     * payer their share".
     */
    fun pairwise(expenses: Collection<ExpenseEffect>, settlements: Collection<Settlement>): List<Debt> {
        // owes[a][b] = how much a owes b in total, before netting a against b.
        val owes = HashMap<Pair<MemberId, MemberId>, Long>()
        fun addOwes(from: MemberId, to: MemberId, amount: Long) {
            if (amount == 0L || from == to) return
            val key = from to to
            owes[key] = Math.addExact(owes[key] ?: 0L, amount)
        }

        for (effect in expenses) {
            val position = sortedMapOf<MemberId, Long>()
            effect.paid.forEach { (m, v) -> position[m] = (position[m] ?: 0L) + v }
            effect.owed.forEach { (m, v) -> position[m] = (position[m] ?: 0L) - v }
            val creditors = position.filterValues { it > 0 }.entries.map { it.key to it.value }
            val debtors = position.filterValues { it < 0 }.entries.map { it.key to -it.value }
            matchInOrder(debtors, creditors) { from, to, amount -> addOwes(from, to, amount) }
        }
        // A settlement from A to B reduces what A owes B, which is the same as B owing A.
        for (s in settlements) addOwes(s.to, s.from, s.amountMinor)

        val result = mutableListOf<Debt>()
        val pairs = owes.keys.map { (a, b) -> if (a < b) a to b else b to a }.toSortedSet(
            compareBy<Pair<MemberId, MemberId>> { it.first }.thenBy { it.second },
        )
        for ((a, b) in pairs) {
            val diff = (owes[a to b] ?: 0L) - (owes[b to a] ?: 0L)
            when {
                diff > 0 -> result += Debt(a, b, diff)
                diff < 0 -> result += Debt(b, a, -diff)
            }
        }
        return result
    }

    /** Matches two equal-total lists of (member, amount), walking both in order. */
    private inline fun matchInOrder(
        debtors: List<Pair<MemberId, Long>>,
        creditors: List<Pair<MemberId, Long>>,
        transfer: (from: MemberId, to: MemberId, amount: Long) -> Unit,
    ) {
        var i = 0
        var j = 0
        var debtLeft = debtors.firstOrNull()?.second ?: 0L
        var creditLeft = creditors.firstOrNull()?.second ?: 0L
        while (i < debtors.size && j < creditors.size) {
            val amount = minOf(debtLeft, creditLeft)
            transfer(debtors[i].first, creditors[j].first, amount)
            debtLeft -= amount
            creditLeft -= amount
            if (debtLeft == 0L && ++i < debtors.size) debtLeft = debtors[i].second
            if (creditLeft == 0L && ++j < creditors.size) creditLeft = creditors[j].second
        }
    }
}
