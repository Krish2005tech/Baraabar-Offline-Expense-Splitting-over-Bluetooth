package com.baraabar.sync.keys

import com.baraabar.crypto.GroupKeys
import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId

/**
 * What a QR invite carries (design §6, Join by QR). Anyone holding it can find
 * the group and ask to join, so it's shown only on the inviter's screen, is
 * single-use, and expires (assumption A35).
 *
 * @property inviter the inviting device. The joiner syncs only with the
 *   device whose handshake proves this identity, so a copied or swapped code
 *   can't send it to an impostor.
 * @property member set to link a new device to this existing member (a second
 *   phone, a restored phone, or someone first added without a phone) instead
 *   of adding a new member.
 */
data class Invite(
    val groupId: GroupId,
    val secret: Blob,
    val epoch: Int,
    val inviter: DeviceId,
    val inviteId: Blob,
    val member: MemberId? = null,
) {
    init {
        require(secret.size == GroupKeys.SECRET_BYTES) { "secret must be 32 bytes" }
        require(inviteId.size == INVITE_ID_BYTES) { "invite id must be 16 bytes" }
        require(epoch >= 0) { "epoch must not be negative" }
    }

    override fun toString() = "Invite(group=$groupId, epoch=$epoch, inviter=$inviter, member=$member)"

    companion object {
        const val INVITE_ID_BYTES = 16
    }
}

/** An invite this phone showed, and until when it can be used. */
data class IssuedInvite(val invite: Invite, val expiresAtMs: Long, val used: Boolean = false)

/** An invite this phone scanned and hasn't completed yet. */
data class PendingJoin(val invite: Invite, val displayName: String)

/**
 * The secrets this phone holds, and its invites. In the app it's backed by
 * Room, with every secret encrypted by a Keystore key.
 */
interface GroupKeyring {
    /** Epoch → secret for each group this phone is a member of. */
    suspend fun secrets(): Map<GroupId, Map<Int, Blob>>

    suspend fun addSecret(groupId: GroupId, epoch: Int, secret: Blob)

    suspend fun issue(invite: IssuedInvite)

    /**
     * Atomically marks the invite as used and returns it, if it exists, is
     * unused and hasn't expired at [nowMs]; otherwise returns null.
     */
    suspend fun useInvite(inviteId: Blob, nowMs: Long): Invite?

    suspend fun pendingJoins(): List<PendingJoin>
    suspend fun addPendingJoin(join: PendingJoin)
    suspend fun removePendingJoin(groupId: GroupId)
}

/**
 * What this phone advertises and recognises: every group it holds secrets
 * for, plus groups it is joining, which it knows only by the invite's secret.
 */
suspend fun GroupKeyring.advertGroups(): List<com.baraabar.sync.advert.AdvertGroup> {
    val member = secrets().map { (g, s) -> com.baraabar.sync.advert.AdvertGroup.of(g, s) }
    val joining = pendingJoins().filter { j -> member.none { it.groupId == j.invite.groupId } }
        .map { com.baraabar.sync.advert.AdvertGroup.of(it.invite.groupId, mapOf(it.invite.epoch to it.invite.secret)) }
    return member + joining
}
