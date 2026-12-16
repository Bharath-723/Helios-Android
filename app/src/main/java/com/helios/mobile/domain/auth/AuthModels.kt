package com.helios.mobile.domain.auth

import androidx.compose.runtime.Immutable

/**
 * Known Firebase authentication provider identifiers surfaced in account state.
 */
@Immutable
enum class AuthProviderId(val rawId: String, val displayLabel: String) {
    PASSWORD("password", "Email/Password"),
    GOOGLE("google.com", "Google"),
    OTHER("other", "Other");

    companion object {
        fun fromRaw(rawId: String): AuthProviderId = when (rawId) {
            PASSWORD.rawId -> PASSWORD
            GOOGLE.rawId -> GOOGLE
            else -> OTHER
        }
    }
}

/**
 * Non-secret representation of the currently authenticated user.
 * Intentionally excludes raw passwords and Firebase ID tokens.
 */
@Immutable
data class AuthUser(
    val uid: String,
    val email: String? = null,
    val displayName: String? = null,
    val photoUrl: String? = null,
    val isEmailVerified: Boolean = false,
    val providers: Set<AuthProviderId> = emptySet(),
) {
    val labelForChip: String
        get() = displayName?.takeIf { it.isNotBlank() }
            ?: email?.takeIf { it.isNotBlank() }
            ?: "Signed in"
}

/**
 * Structured categories for authentication, Google Credential Manager, and linking failures.
 */
@Immutable
enum class AuthErrorCode {
    VALIDATION_ERROR,
    CANCELLED,
    NO_AUTHORIZED_ACCOUNT,
    INVALID_CREDENTIALS,
    INVALID_EMAIL,
    WEAK_PASSWORD,
    EMAIL_ALREADY_IN_USE,
    ACCOUNT_COLLISION_REQUIRES_LINKING,
    CREDENTIAL_ALREADY_IN_USE,
    REAUTHENTICATION_REQUIRED,
    MISSING_SHA_OR_OAUTH_CONFIG,
    PROVIDER_DISABLED,
    NETWORK_ERROR,
    TOO_MANY_REQUESTS,
    USER_DISABLED,
    UNKNOWN,
}

/**
 * Reactive UI-safe authentication lifecycle state observed via `StateFlow`.
 */
@Immutable
sealed interface AuthState {
    data object Unauthenticated : AuthState

    data class Authenticating(
        val actionLabel: String = "Authenticating…",
    ) : AuthState

    data class Authenticated(
        val user: AuthUser,
    ) : AuthState

    data class AuthenticationError(
        val message: String,
        val code: AuthErrorCode,
        val previousUser: AuthUser? = null,
    ) : AuthState
}

/**
 * Result returned by synchronous-looking suspend authentication operations.
 */
sealed interface AuthActionResult<out T> {
    data class Success<T>(val data: T) : AuthActionResult<T>
    data class Failure(
        val message: String,
        val code: AuthErrorCode,
    ) : AuthActionResult<Nothing>
}

/**
 * Result from Android Credential Manager Google Sign-In UI acquisition.
 * [idToken] is redacted in [toString] so credentials cannot leak into diagnostics or logs.
 */
sealed interface GoogleCredentialResult {
    data class Success(val idToken: String) : GoogleCredentialResult {
        init {
            require(idToken.isNotBlank()) { "Google ID token must not be blank." }
        }

        override fun toString(): String = "GoogleCredentialResult.Success(idToken=[REDACTED])"
    }

    data object Cancelled : GoogleCredentialResult

    data class Failure(
        val message: String,
        val code: AuthErrorCode,
    ) : GoogleCredentialResult
}

/**
 * Result of requesting the signed-in user's Firebase ID token for backend API authorization.
 * [token] is redacted in [toString] so credentials never leak into diagnostics or logs.
 */
sealed interface AuthIdTokenResult {
    data class Success(
        val token: String,
        val expiresAtEpochMs: Long? = null,
    ) : AuthIdTokenResult {
        init {
            require(token.isNotBlank()) { "Firebase ID token must not be blank." }
        }

        override fun toString(): String =
            "AuthIdTokenResult.Success(token=[REDACTED], expiresAtEpochMs=$expiresAtEpochMs)"
    }

    data object SignedOut : AuthIdTokenResult

    data class Failure(
        val message: String,
        val code: AuthErrorCode,
    ) : AuthIdTokenResult
}
