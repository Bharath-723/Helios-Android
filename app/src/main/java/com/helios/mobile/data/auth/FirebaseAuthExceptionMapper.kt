package com.helios.mobile.data.auth

import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuthException
import com.helios.mobile.domain.auth.AuthErrorCode

/**
 * Deterministic, unit-testable mapper from Firebase Auth exceptions and error codes into
 * safe user-facing messages and structured [AuthErrorCode] values.
 */
internal object FirebaseAuthExceptionMapper {

    fun mapThrowable(throwable: Throwable): Pair<AuthErrorCode, String> {
        if (throwable is FirebaseNetworkException) {
            return AuthErrorCode.NETWORK_ERROR to
                "Network error while contacting Firebase Authentication. Check your connection and try again."
        }
        if (throwable is FirebaseTooManyRequestsException) {
            return AuthErrorCode.TOO_MANY_REQUESTS to
                "Too many authentication attempts. Please wait a moment and try again."
        }
        if (throwable is FirebaseAuthException) {
            return mapErrorCode(
                errorCode = throwable.errorCode,
                rawMessage = throwable.message.orEmpty(),
            )
        }
        return mapRawMessage(throwable.message.orEmpty())
    }

    fun mapErrorCode(
        errorCode: String,
        rawMessage: String = "",
    ): Pair<AuthErrorCode, String> = when (errorCode) {
        "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL" ->
            AuthErrorCode.ACCOUNT_COLLISION_REQUIRES_LINKING to
                "An account already exists with this email using a different sign-in method. Sign in with your existing method first, then explicitly link Google from Account Settings."

        "ERROR_CREDENTIAL_ALREADY_IN_USE" ->
            AuthErrorCode.CREDENTIAL_ALREADY_IN_USE to
                "This Google account is already linked to a different HELIOS account."

        "ERROR_EMAIL_ALREADY_IN_USE" ->
            AuthErrorCode.EMAIL_ALREADY_IN_USE to
                "An account with this email address already exists."

        "ERROR_REQUIRES_RECENT_LOGIN" ->
            AuthErrorCode.REAUTHENTICATION_REQUIRED to
                "Please re-enter your current password to confirm account linking."

        "ERROR_USER_DISABLED" ->
            AuthErrorCode.USER_DISABLED to
                "This user account has been disabled in Firebase."

        "ERROR_WEAK_PASSWORD" ->
            AuthErrorCode.WEAK_PASSWORD to
                "Password is too weak. Use at least 6 characters."

        "ERROR_INVALID_EMAIL" ->
            AuthErrorCode.INVALID_EMAIL to
                "Please enter a valid email address."

        "ERROR_WRONG_PASSWORD",
        "ERROR_USER_NOT_FOUND",
        "ERROR_INVALID_CREDENTIAL",
        "ERROR_INVALID_LOGIN_CREDENTIALS" ->
            AuthErrorCode.INVALID_CREDENTIALS to
                "Invalid email or password credentials."

        "ERROR_OPERATION_NOT_ALLOWED" ->
            AuthErrorCode.PROVIDER_DISABLED to
                "This sign-in provider is disabled in Firebase Console. Enable it under Authentication -> Sign-in method."

        "ERROR_INVALID_IDP_RESPONSE" ->
            AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG to
                "Google OAuth configuration or Android SHA fingerprint verification failed."

        "ERROR_NETWORK_REQUEST_FAILED" ->
            AuthErrorCode.NETWORK_ERROR to
                "Network error while contacting Firebase Authentication. Check your connection and try again."

        "ERROR_TOO_MANY_REQUESTS" ->
            AuthErrorCode.TOO_MANY_REQUESTS to
                "Too many authentication attempts. Please wait a moment and try again."

        else -> mapRawMessage(rawMessage)
    }

    fun mapRawMessage(rawMessage: String): Pair<AuthErrorCode, String> {
        val normalized = rawMessage.lowercase()
        return when {
            normalized.contains("developer_error") ||
                normalized.contains("10:") ||
                normalized.contains("28444") ||
                normalized.contains("sha") ||
                normalized.contains("oauth") ->
                AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG to
                    "Google Sign-In OAuth configuration or SHA-1/SHA-256 fingerprint is missing or invalid."

            normalized.contains("network") ||
                normalized.contains("timeout") ||
                normalized.contains("unable to resolve host") ->
                AuthErrorCode.NETWORK_ERROR to
                    "Network error while contacting Firebase Authentication."

            else ->
                AuthErrorCode.UNKNOWN to
                    "Authentication failed. Please check your configuration and try again."
        }
    }
}
