package com.baraabar.domain.balance

import com.baraabar.domain.id.MemberId

/**
 * Suggests a short list of payments that settles every balance.
 *
 * Greedy rule: repeatedly have the member who owes the most pay the member who
 * is owed the most, as much as one of them needs to reach zero. Ties go to the
 * smaller member ID, so every phone suggests the same payments.
 *
 * **Bound:** each payment brings at least one member to zero, and the last
 * payment brings two, so `k` members with non-zero balances need at most
 * `k − 1` payments.
 *
 * **Not optimal:** the true minimum is `k` minus the largest number of
 * disjoint groups whose balances each add up to zero. Finding that is NP-hard
 * (it contains subset-sum). For example, with balances `{−4, −5, +5, −4, +8}`
 * greedy uses 4 payments where 3 are enough (see `DebtSimplifierTest`).
 */
object DebtSimplifier {

    fun simplify(netBalances: Map<MemberId, Long>): List<Debt> {
        val total = netBalances.values.fold(0L, Math::addExact)
        require(total == 0L) { "Balances must sum to zero, got $total" }

        val balance = netBalances.filterValues { it != 0L }.toSortedMap()
        val payments = mutableListOf<Debt>()
        while (balance.isNotEmpty()) {
            // On ties, maxBy and minBy return the first entry in the sorted map, which has the smallest ID.
            val creditor = balance.entries.maxBy { it.value }
            val debtor = balance.entries.minBy { it.value }
            val amount = minOf(creditor.value, -debtor.value)
            payments += Debt(from = debtor.key, to = creditor.key, amountMinor = amount)

            val creditorId = creditor.key
            val debtorId = debtor.key
            update(balance, creditorId, balance.getValue(creditorId) - amount)
            update(balance, debtorId, balance.getValue(debtorId) + amount)
        }
        return payments
    }

    private fun update(balance: MutableMap<MemberId, Long>, member: MemberId, value: Long) {
        if (value == 0L) balance.remove(member) else balance[member] = value
    }
}
