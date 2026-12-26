package com.baraabar.domain.policy

/** Validation for user-entered names, shared by the command layer and projection. */
object NameRules {
    fun isValidGroupName(name: String): Boolean =
        name.isNotBlank() && name.length <= Policy.maxGroupNameLength && name.none { it.isISOControl() }

    fun isValidDisplayName(name: String): Boolean =
        name.isNotBlank() && name.length <= Policy.maxDisplayNameLength && name.none { it.isISOControl() }
}
