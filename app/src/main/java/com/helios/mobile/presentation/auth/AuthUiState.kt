package com.helios.mobile.presentation.auth

import androidx.compose.runtime.Immutable
import com.helios.mobile.domain.auth.AuthErrorCode
import com.helios.mobile.domain.auth.AuthState

/**
 * Immutable UI state for Firebase Authentication flows.
 * Passwords, Google ID tokens, and Firebase ID tokens are intentionally excluded.
 */
@Immutable
data class AuthUiState(
    val authState: AuthState = AuthState.Unauthenticated,
    val infoMessage: String? = null,
    val errorMessage: String? = null,
    val errorCode: AuthErrorCode? = null,
    val requiresReauthenticationForLinking: Boolean = false,
) {
    val isBusy: Boolean
        get() = authState is AuthState.Authenticating
}
