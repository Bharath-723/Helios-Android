package com.helios.mobile.data.auth

import com.helios.mobile.domain.auth.AuthActionResult
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.AuthIdTokenResult
import com.helios.mobile.domain.auth.AuthRepository
import com.helios.mobile.domain.auth.AuthState
import com.helios.mobile.domain.auth.AuthUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [AuthRepository] implementation backed by Firebase Authentication.
 *
 * Automatically restores any persisted Firebase session via [FirebaseAuthGateway.observeAuthUser],
 * emits immutable [AuthState] snapshots without passwords or ID tokens, and enforces explicit
 * authenticated account linking instead of auto-merging accounts by email.
 */
internal class FirebaseAuthRepository(
    private val gateway: FirebaseAuthGateway,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    private val mapError: (Throwable) -> Pair<AuthErrorCode, String> = FirebaseAuthExceptionMapper::mapThrowable,
    private val onSessionChanged: (isSignedIn: Boolean) -> Unit = {},
) : AuthRepository {

    private val authMutex = Mutex()
    private val _authState = MutableStateFlow<AuthState>(
        gateway.currentUser()?.let { AuthState.Authenticated(it) } ?: AuthState.Unauthenticated
    )
    override val authState: StateFlow<AuthState> = _authState.asStateFlow()

    init {
        scope.launch {
            gateway.observeAuthUser().collect { user ->
                // Preserve transient Authenticating or AuthenticationError feedback during active flows.
                val current = _authState.value
                if (current !is AuthState.Authenticating && current !is AuthState.AuthenticationError) {
                    _authState.value = if (user != null) {
                        AuthState.Authenticated(user)
                    } else {
                        AuthState.Unauthenticated
                    }
                }
                onSessionChanged(user != null)
            }
        }
    }

    override fun currentUser(): AuthUser? = gateway.currentUser()

    override suspend fun signUpWithEmail(
        email: String,
        password: String,
        displayName: String?,
    ): AuthActionResult<AuthUser> {
        val trimmedEmail = email.trim()
        validateEmailFormat(trimmedEmail)?.let { errorMsg ->
            _authState.value = AuthState.AuthenticationError(
                message = errorMsg,
                code = AuthErrorCode.INVALID_EMAIL,
                previousUser = gateway.currentUser(),
            )
            return AuthActionResult.Failure(errorMsg, AuthErrorCode.INVALID_EMAIL)
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            val msg = "Password must be at least $MIN_PASSWORD_LENGTH characters long."
            _authState.value = AuthState.AuthenticationError(
                message = msg,
                code = AuthErrorCode.WEAK_PASSWORD,
                previousUser = gateway.currentUser(),
            )
            return AuthActionResult.Failure(msg, AuthErrorCode.WEAK_PASSWORD)
        }

        return runAuthAction("Creating account…") {
            val user = gateway.createUserWithEmailAndPassword(
                email = trimmedEmail,
                password = password,
                displayName = displayName?.trim()?.takeIf { it.isNotEmpty() },
            )
            _authState.value = AuthState.Authenticated(user)
            user
        }
    }

    override suspend fun signInWithEmail(
        email: String,
        password: String,
    ): AuthActionResult<AuthUser> {
        val trimmedEmail = email.trim()
        validateEmailFormat(trimmedEmail)?.let { errorMsg ->
            _authState.value = AuthState.AuthenticationError(
                message = errorMsg,
                code = AuthErrorCode.INVALID_EMAIL,
                previousUser = gateway.currentUser(),
            )
            return AuthActionResult.Failure(errorMsg, AuthErrorCode.INVALID_EMAIL)
        }
        if (password.isBlank()) {
            val msg = "Password cannot be empty."
            _authState.value = AuthState.AuthenticationError(
                message = msg,
                code = AuthErrorCode.VALIDATION_ERROR,
                previousUser = gateway.currentUser(),
            )
            return AuthActionResult.Failure(msg, AuthErrorCode.VALIDATION_ERROR)
        }

        return runAuthAction("Signing in…") {
            val user = gateway.signInWithEmailAndPassword(trimmedEmail, password)
            _authState.value = AuthState.Authenticated(user)
            user
        }
    }

    override suspend fun sendPasswordReset(email: String): AuthActionResult<Unit> {
        val trimmedEmail = email.trim()
        validateEmailFormat(trimmedEmail)?.let { errorMsg ->
            _authState.value = AuthState.AuthenticationError(
                message = errorMsg,
                code = AuthErrorCode.INVALID_EMAIL,
                previousUser = gateway.currentUser(),
            )
            return AuthActionResult.Failure(errorMsg, AuthErrorCode.INVALID_EMAIL)
        }

        return runAuthAction("Sending password reset email…") {
            gateway.sendPasswordResetEmail(trimmedEmail)
            restoreBaselineState()
            Unit
        }
    }

    override suspend fun signInWithGoogleIdToken(googleIdToken: String): AuthActionResult<AuthUser> {
        if (googleIdToken.isBlank()) {
            val msg = "Google ID token was empty."
            _authState.value = AuthState.AuthenticationError(
                message = msg,
                code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
                previousUser = gateway.currentUser(),
            )
            return AuthActionResult.Failure(msg, AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG)
        }

        return runAuthAction("Signing in with Google…") {
            // Never auto-link on collision: FirebaseAuthUserCollisionException propagates to
            // AuthenticationError(ACCOUNT_COLLISION_REQUIRES_LINKING).
            val user = gateway.signInWithGoogleIdToken(googleIdToken)
            _authState.value = AuthState.Authenticated(user)
            user
        }
    }

    override suspend fun reauthenticateWithEmail(password: String): AuthActionResult<Unit> {
        val signedInUser = gateway.currentUser()
            ?: return AuthActionResult.Failure(
                message = "You must be signed in before reauthenticating.",
                code = AuthErrorCode.VALIDATION_ERROR,
            )
        if (password.isBlank()) {
            val msg = "Current password is required to reauthenticate."
            _authState.value = AuthState.AuthenticationError(
                message = msg,
                code = AuthErrorCode.VALIDATION_ERROR,
                previousUser = signedInUser,
            )
            return AuthActionResult.Failure(msg, AuthErrorCode.VALIDATION_ERROR)
        }

        return runAuthAction("Verifying current password…") {
            gateway.reauthenticateWithEmail(password)
            _authState.value = AuthState.Authenticated(gateway.currentUser() ?: signedInUser)
            Unit
        }
    }

    override suspend fun linkGoogleIdToken(googleIdToken: String): AuthActionResult<AuthUser> {
        val signedInUser = gateway.currentUser()
        if (signedInUser == null) {
            val msg = "Sign in to your existing account first before linking Google."
            _authState.value = AuthState.AuthenticationError(
                message = msg,
                code = AuthErrorCode.VALIDATION_ERROR,
                previousUser = null,
            )
            return AuthActionResult.Failure(msg, AuthErrorCode.VALIDATION_ERROR)
        }
        if (googleIdToken.isBlank()) {
            val msg = "Google ID token was empty."
            _authState.value = AuthState.AuthenticationError(
                message = msg,
                code = AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG,
                previousUser = signedInUser,
            )
            return AuthActionResult.Failure(msg, AuthErrorCode.MISSING_SHA_OR_OAUTH_CONFIG)
        }

        return runAuthAction("Linking Google account…") {
            val updated = gateway.linkWithGoogleIdToken(googleIdToken)
            _authState.value = AuthState.Authenticated(updated)
            updated
        }
    }

    override suspend fun getIdToken(forceRefresh: Boolean): AuthIdTokenResult {
        if (gateway.currentUser() == null) {
            return AuthIdTokenResult.SignedOut
        }
        return try {
            val raw = gateway.getIdToken(forceRefresh) ?: return AuthIdTokenResult.SignedOut
            if (raw.token.isBlank()) {
                return AuthIdTokenResult.Failure(
                    message = "Firebase Auth returned an empty ID token.",
                    code = AuthErrorCode.UNKNOWN,
                )
            }
            val expiresAtEpochMs = raw.expirationEpochSeconds
                .takeIf { it > 0L }
                ?.let { seconds ->
                    if (seconds >= 1_000_000_000_000L) seconds else seconds * 1_000L
                }
            AuthIdTokenResult.Success(
                token = raw.token,
                expiresAtEpochMs = expiresAtEpochMs,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            AuthIdTokenResult.Failure(message = message, code = code)
        }
    }

    override fun signOut() {
        gateway.signOut()
        _authState.value = AuthState.Unauthenticated
        onSessionChanged(false)
    }

    override fun clearError() {
        if (_authState.value is AuthState.AuthenticationError) {
            restoreBaselineState()
        }
    }

    private fun restoreBaselineState() {
        val user = gateway.currentUser()
        _authState.value = if (user != null) {
            AuthState.Authenticated(user)
        } else {
            AuthState.Unauthenticated
        }
    }

    private suspend inline fun <T> runAuthAction(
        label: String,
        crossinline block: suspend () -> T,
    ): AuthActionResult<T> = authMutex.withLock {
        val userBefore = gateway.currentUser()
        _authState.value = AuthState.Authenticating(label)
        try {
            val value = block()
            AuthActionResult.Success(value)
        } catch (cancelled: CancellationException) {
            restoreBaselineState()
            throw cancelled
        } catch (throwable: Throwable) {
            val (code, message) = mapError(throwable)
            _authState.value = AuthState.AuthenticationError(
                message = message,
                code = code,
                previousUser = gateway.currentUser() ?: userBefore,
            )
            AuthActionResult.Failure(message = message, code = code)
        }
    }

    companion object {
        const val MIN_PASSWORD_LENGTH = 6
        private val EMAIL_REGEX = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")

        fun validateEmailFormat(email: String): String? = when {
            email.isBlank() -> "Email address cannot be empty."
            !EMAIL_REGEX.matches(email) -> "Please enter a valid email address."
            else -> null
        }
    }
}
