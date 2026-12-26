package com.baraabar.data.keys

import androidx.room.withTransaction
import com.baraabar.data.db.BaraabarDatabase
import com.baraabar.data.db.GroupSecretEntity
import com.baraabar.data.db.IssuedInviteEntity
import com.baraabar.data.db.PendingJoinEntity
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId
import com.baraabar.sync.keys.GroupKeyring
import com.baraabar.sync.keys.Invite
import com.baraabar.sync.keys.IssuedInvite
import com.baraabar.sync.keys.PendingJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The app's [GroupKeyring]. Every secret is wrapped by [wrapper] before it
 * reaches Room. A row that fails to unwrap (altered, or the Keystore key was
 * lost, for example after a factory reset restored the files) is skipped,
 * never trusted.
 */
class RoomGroupKeyring(private val db: BaraabarDatabase, private val wrapper: SecretWrapper) : GroupKeyring {
    private val dao = db.keyring()

    override suspend fun secrets(): Map<GroupId, Map<Int, Blob>> {
        val result = LinkedHashMap<GroupId, MutableMap<Int, Blob>>()
        for (row in dao.secrets()) {
            val plain = wrapper.unwrap(row.wrapped) ?: continue
            result.getOrPut(GroupId(row.groupId)) { sortedMapOf() }[row.epoch] = Blob.of(plain)
        }
        return result
    }

    /** The groups this phone holds a secret for, as they change. */
    fun observeGroupsWithSecrets(): Flow<Set<GroupId>> = dao.observeSecrets().map { rows -> rows.map { GroupId(it.groupId) }.toSet() }

    override suspend fun addSecret(groupId: GroupId, epoch: Int, secret: Blob) =
        dao.upsertSecret(GroupSecretEntity(groupId.hex, epoch, wrapper.wrap(secret.toBytes())))

    override suspend fun issue(invite: IssuedInvite) {
        val i = invite.invite
        dao.insertInvite(
            IssuedInviteEntity(i.inviteId.hex, i.groupId.hex, i.epoch, i.inviter.hex, i.member?.hex, wrapper.wrap(i.secret.toBytes()), invite.expiresAtMs, invite.used),
        )
    }

    override suspend fun useInvite(inviteId: Blob, nowMs: Long): Invite? = db.withTransaction {
        val row = dao.invite(inviteId.hex) ?: return@withTransaction null
        if (dao.markUsed(inviteId.hex, nowMs) != 1) return@withTransaction null
        val secret = wrapper.unwrap(row.wrappedSecret) ?: return@withTransaction null
        Invite(GroupId(row.groupId), Blob.of(secret), row.epoch, DeviceId(row.inviter), Blob(row.inviteId), row.memberId?.let(::MemberId))
    }

    /** Forgets invites that expired or were used; they can't be used again anyway. */
    suspend fun pruneInvites(nowMs: Long) = dao.deleteFinishedInvites(nowMs)

    override suspend fun pendingJoins(): List<PendingJoin> = dao.pendingJoins().mapNotNull(::toJoin)

    fun observePendingJoins(): Flow<List<PendingJoin>> = dao.observePendingJoins().map { rows -> rows.mapNotNull(::toJoin) }

    override suspend fun addPendingJoin(join: PendingJoin) {
        val i = join.invite
        dao.upsertPendingJoin(
            PendingJoinEntity(i.groupId.hex, i.epoch, i.inviter.hex, i.inviteId.hex, i.member?.hex, wrapper.wrap(i.secret.toBytes()), join.displayName),
        )
    }

    override suspend fun removePendingJoin(groupId: GroupId) = dao.deletePendingJoin(groupId.hex)

    private fun toJoin(row: PendingJoinEntity): PendingJoin? {
        val secret = wrapper.unwrap(row.wrappedSecret) ?: return null
        val invite = Invite(GroupId(row.groupId), Blob.of(secret), row.epoch, DeviceId(row.inviter), Blob(row.inviteId), row.memberId?.let(::MemberId))
        return PendingJoin(invite, row.displayName)
    }
}
