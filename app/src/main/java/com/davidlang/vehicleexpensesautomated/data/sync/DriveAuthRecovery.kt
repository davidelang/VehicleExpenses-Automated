package com.davidlang.vehicleexpensesautomated.data.sync

import android.content.Intent

object DriveAuthRecovery {

    const val NEED_REMOTE_CONSENT_MESSAGE = "Approve Drive access on the next screen"

    fun extractRecoveryIntent(throwable: Throwable): Intent? {
        var current: Throwable? = throwable
        while (current != null) {
            when (current) {
                is OAuthRecoverableException -> return current.recoveryIntent
                is DriveRecoverableAuthException -> return current.recoveryIntent
            }
            current = current.cause
        }
        return null
    }

    fun wrapIfRecoverable(throwable: Throwable): Throwable {
        val intent = extractRecoveryIntent(throwable) ?: return throwable
        return DriveRecoverableAuthException(intent)
    }

    fun userMessage(throwable: Throwable): String = when (throwable) {
        is DriveRecoverableAuthException -> throwable.message ?: NEED_REMOTE_CONSENT_MESSAGE
        else -> {
            val intent = extractRecoveryIntent(throwable)
            if (intent != null) NEED_REMOTE_CONSENT_MESSAGE
            else "${throwable.javaClass.simpleName}: ${throwable.message ?: "Drive operation failed"}"
        }
    }

    fun needsRemoteConsent(throwable: Throwable): Boolean =
        throwable is DriveRecoverableAuthException || extractRecoveryIntent(throwable) != null
}

/** Thrown when Google Drive needs in-app consent; launch [recoveryIntent] then retry once. */
class DriveRecoverableAuthException(
    val recoveryIntent: Intent,
    override val message: String = DriveAuthRecovery.NEED_REMOTE_CONSENT_MESSAGE,
) : Exception(message)
