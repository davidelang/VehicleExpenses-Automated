package com.davidlang.vehicleexpensesautomated.data.sync

import android.content.Intent

/**
 * Thrown when OAuth authorization or re-authorization is required.
 * [recoveryIntent] is an AppAuth authorization intent if known/possible, or null if the user must initiate sign-in.
 */
class OAuthRecoverableException(
    val recoveryIntent: Intent? = null,
    override val message: String = "Authorization required",
    cause: Throwable? = null,
) : Exception(message, cause)
