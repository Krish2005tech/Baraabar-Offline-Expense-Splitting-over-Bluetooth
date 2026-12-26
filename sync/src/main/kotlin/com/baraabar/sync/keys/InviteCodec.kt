package com.baraabar.sync.keys

import com.baraabar.domain.id.Blob
import com.baraabar.domain.id.DeviceId
import com.baraabar.domain.id.GroupId
import com.baraabar.domain.id.MemberId

/**
 * The text inside an invite QR code:
 *
 * ```
 * baraabar:j?v=1&g=<group id>&s=<secret>&e=<epoch>&f=<inviter device id>&i=<invite id>[&m=<member id>]
 * ```
 *
 * All values are lowercase hex except the decimal epoch. About 210
 * characters, which fits a QR code that scans quickly from another screen.
 */
object InviteCodec {
    const val PREFIX = "baraabar:j?"
    const val VERSION = 1

    fun encode(invite: Invite): String = buildString {
        append(PREFIX)
        append("v=").append(VERSION)
        append("&g=").append(invite.groupId.hex)
        append("&s=").append(invite.secret.hex)
        append("&e=").append(invite.epoch)
        append("&f=").append(invite.inviter.hex)
        append("&i=").append(invite.inviteId.hex)
        invite.member?.let { append("&m=").append(it.hex) }
    }

    sealed interface Result {
        data class Ok(val invite: Invite) : Result
        data class Invalid(val reason: String) : Result
    }

    /** Parses scanned or pasted text. Never throws. */
    fun decode(text: String): Result {
        val trimmed = text.trim()
        if (!trimmed.startsWith(PREFIX)) return Result.Invalid("Not a Baraabar invite")
        val fields = HashMap<String, String>()
        for (part in trimmed.removePrefix(PREFIX).split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) return Result.Invalid("Damaged invite")
            if (fields.put(part.substring(0, eq), part.substring(eq + 1)) != null) return Result.Invalid("Damaged invite")
        }
        if (fields["v"] != VERSION.toString()) return Result.Invalid("This invite needs a newer version of the app")
        return try {
            Result.Ok(
                Invite(
                    groupId = GroupId(fields.getValue("g")),
                    secret = Blob(fields.getValue("s")),
                    epoch = fields.getValue("e").toInt(),
                    inviter = DeviceId(fields.getValue("f")),
                    inviteId = Blob(fields.getValue("i")),
                    member = fields["m"]?.let(::MemberId),
                ),
            )
        } catch (e: NoSuchElementException) {
            Result.Invalid("Damaged invite")
        } catch (e: IllegalArgumentException) {
            Result.Invalid("Damaged invite")
        }
    }
}
