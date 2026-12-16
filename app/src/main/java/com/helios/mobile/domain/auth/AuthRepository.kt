package com.helios.mobile.domain.auth

import kotlinx.coroutines.flow.StateFlow

/**
 * Authentication contract decoupled from Firebase SDK and Android UI.
 */
interface AuthRepository {
    val authState: StateFlow<AuthState>

    fun currentUser(): AuthUser?

    suspend fun signUpWithEmail(
        email: String,
        password: String,
        displayName: String? = null,
    ): AuthActionResult<AuthUser>

    suspend fun signInWithEmail(
        email: String,
        password: String,
    ): AuthActionResult<AuthUser>

    suspend fun sendPasswordReset(email: String): AuthActionResult<Unit>

    suspend fun signInWithGoogleIdToken(googleIdToken: String): AuthActionResult<AuthUser>

    suspend fun reauthenticateWithEmail(password: String): AuthActionResult<Unit>

    suspend fun linkGoogleIdToken(googleIdToken: String): AuthActionResult<AuthUser>

    suspend fun getIdToken(forceRefresh: Boolean = false): AuthIdTokenResult

    fun signOut()

    fun clearError()
}
