package com.baraabar.sync.testing

import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.GroupId
import com.baraabar.sync.keys.GroupKeyring
import com.baraabar.sync.keys.Invite
import com.baraabar.sync.keys.IssuedInvite
import com.baraabar.sync.keys.PendingJoin

/** A [GroupKeyring] in memory, for tests and simulations. */
class InMemoryGroupKeyring : GroupKeyring {
    private val lock = Any()
    private val secrets = LinkedHashMap<GroupId, MutableMap<Int, Blob>>()
    private val issued = LinkedHashMap<Blob, IssuedInvite>()
    private val joins = LinkedHashMap<GroupId, PendingJoin>()

    override suspend fun secrets(): Map<GroupId, Map<Int, Blob>> = synchronized(lock) { secrets.mapValues { it.value.toMap() } }

    override suspend fun addSecret(groupId: GroupId, epoch: Int, secret: Blob) {
        synchronized(lock) { secrets.getOrPut(groupId) { sortedMapOf() }[epoch] = secret }
    }

    override suspend fun issue(invite: IssuedInvite) {
        synchronized(lock) { issued[invite.invite.inviteId] = invite }
    }

    override suspend fun useInvite(inviteId: Blob, nowMs: Long): Invite? = synchronized(lock) {
        val i = issued[inviteId] ?: return null
        if (i.used || nowMs >= i.expiresAtMs) return null
        issued[inviteId] = i.copy(used = true)
        i.invite
    }

    override suspend fun pendingJoins(): List<PendingJoin> = synchronized(lock) { joins.values.toList() }

    override suspend fun addPendingJoin(join: PendingJoin) {
        synchronized(lock) { joins[join.invite.groupId] = join }
    }

    override suspend fun removePendingJoin(groupId: GroupId) {
        synchronized(lock) { joins.remove(groupId) }
    }
}
